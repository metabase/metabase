(ns metabase.app-db.custom-migrations
  "Custom liquibase migrations, so we can manipulate data with Clojure.

  We prefer to use SQL migrations in most cases because they are likely to be more performant and stable. However,
  there are some cases where we need to do something that is not possible or very difficult with SQL, such as JSON
  manipulation.

  Migrations demand a higher level of reliability than normal code, so be careful about what these migrations depend
  on. If the code the migration depends on changes, the migration could corrupt app dbs and be very difficult to
  recover from.

  If you need to use code from elsewhere, consider copying it into this namespace to minimize risk of the code
  changing behaviour."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.pprint :as pprint]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.scheduler :as qs]
   [clojurewerkz.quartzite.triggers :as triggers]
   [environ.core :as env]
   [medley.core :as m]
   [metabase.app-db.connection :as mdb.connection]
   [metabase.app-db.custom-migrations.llm-providers :as llm-providers]
   [metabase.app-db.custom-migrations.metrics-v2 :as metrics-v2]
   [metabase.app-db.custom-migrations.pulse-to-notification :as pulse-to-notification]
   [metabase.app-db.custom-migrations.reserve-at-symbol-user-attributes :as reserve-at-symbol-user-attributes]
   [metabase.app-db.custom-migrations.util :as custom-migrations.util]
   [metabase.app-db.quartz]
   [metabase.app-db.setting :as mdb.setting]
   [metabase.config.core :as config]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.encryption :as encryption]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.match :as match]
   [toucan2.core :as t2]
   [toucan2.execute :as t2.execute])
  (:import
   (java.sql Connection)
   (java.util Locale)
   (liquibase Scope)
   (liquibase.change Change)
   (liquibase.change.custom CustomTaskChange CustomTaskRollback)
   (liquibase.database Database)
   (liquibase.exception ValidationErrors)))

(set! *warn-on-reflection* true)

(defn should-execute-change?
  "Check if the change is supposed to be executed.
  This is a work around. The rollback method is called twice: once
  for generating MDC data and once for actually making the change.
  The same problem has been fixed for forward changes in Liquibase
  but for rollback it has not."
  []
  (.equals Boolean/TRUE (.get (Scope/getCurrentScope) Change/SHOULD_EXECUTE true)))

(defmacro define-reversible-migration
  "Define a reversible custom migration. Both the forward and reverse migrations are defined using the same structure,
  similar to the bodies of multi-arity Clojure functions.

  Example:

  ```clj
  (define-reversible-migration ExampleMigrationName
   (migration-body)
   (reverse-migration-body)))
  ```"
  [name migration-body reverse-migration-body]
  `(defrecord ~name []
     CustomTaskChange
     (execute [_# database#]
       (t2/with-transaction [_conn#]
         ~migration-body))
     (getConfirmationMessage [_#]
       (str "Custom migration: " ~name))
     (setUp [_#])
     (validate [_# _database#]
       (ValidationErrors.))
     (setFileOpener [_# _resourceAccessor#])

     CustomTaskRollback
     (rollback [_# database#]
       (t2/with-transaction [_conn#]
         (when (should-execute-change?)
           ~reverse-migration-body)))))

(defn no-op
  "No-op rollback function; does not log to avoid confusion #44400"
  [_n])

(defmacro define-migration
  "Define a custom migration without a reverse migration."
  [name & migration-body]
  `(define-reversible-migration ~name (do ~@migration-body) (no-op ~(str name))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                    HELPERS                                                     |
;;; +----------------------------------------------------------------------------------------------------------------+

;; metabase.util/upper-case-en
(defn- upper-case-en
  ^String [s]
  (when s
    (.toUpperCase (str s) Locale/US)))

;; metabase.util/lower-case-en
(defn- lower-case-en
  ^String [s]
  (when s
    (.toLowerCase (str s) Locale/US)))

(defn json-in
  "Default in function for columns given a Toucan type `:json`. Serializes object as JSON."
  [obj]
  (if (string? obj)
    obj
    (json/encode obj)))

(defn- json-out [s keywordize-keys?]
  (if (string? s)
    (try
      (json/decode s keywordize-keys?)
      (catch Throwable e
        (log/errorf "Error parsing JSON: %s" (ex-message e))
        s))
    s))

(defn- encrypted-json-in
  "Serialize `v` to replace `stored`, the encrypted-json column value it was derived from, keeping the column as it
  was: encrypted when `stored` decrypts with the current key, plaintext otherwise. A migration that rewrites a row
  never changes whether it is encrypted at rest; the startup sweep does that, with a warning."
  [stored v]
  (cond-> (json-in v)
    (encryption/decryptable-string? stored) encryption/encrypt))

(defn- encrypted-json-out
  "Lenient deserialize of an encrypted-json column that tolerates plaintext at rest, for reading legacy rows during
  migrations. Mirrors [[metabase.models.interface/encrypted-json-in]]'s inverse from before that read became strict."
  [v]
  (try
    (json/decode+kw (encryption/maybe-decrypt-accepting-plaintext v))
    (catch Throwable e
      (if (or (encryption/possibly-encrypted-string? v)
              (encryption/possibly-encrypted-bytes? v))
        (log/errorf "Could not decrypt encrypted field! Have you forgot to set MB_ENCRYPTION_SECRET_KEY?: %s" (ex-message e))
        (log/errorf "Error parsing JSON: %s" (ex-message e)))  ; same message as in `json-out`
      v)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                  MIGRATIONS                                                    |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private base-path-regex
  #"^(/db/\d+(?:/schema/(?:(?:[^\\/])|(?:\\/)|(?:\\\\))*(?:/table/\d+?)?)?/)((native/)|(query/(segmented/)?))?$")

(defn- ->v2-paths
  "Converts v1 data permission paths into v2 data and query permissions paths. This is similar to `->v2-path` in
   metabase.permissions.models.permissions but somewhat simplified for the migration use case."
  [v1-path]
  (if-let [base-path (second (re-find base-path-regex v1-path))]
    ;; For (almost) all v1 data paths, we simply extract the base path (e.g. "/db/1/schema/PUBLIC/table/1/")
    ;; and construct new v2 paths by adding prefixes to the base path.
    [(str "/data" base-path) (str "/query" base-path)]
    ;; For the specific v1 path that grants full data access but no native query access, we add a
    ;; /schema/ suffix to the corresponding v2 query permission path.
    (when-let [db-id (second (re-find #"^/db/(\d+)/schema/$" v1-path))]
      [(str "/data/db/" db-id "/") (str "/query/db/" db-id "/schema/")])))

(define-reversible-migration SplitDataPermissions
  (let [current-perms-set (t2/select-fn-set
                           (juxt :object :group_id)
                           :permissions
                           {:where [:or
                                    [:like :object [:literal "/db/%"]]
                                    [:like :object [:literal "/data/db/%"]]
                                    [:like :object [:literal "/query/db/%"]]]})
        v2-perms-set      (into #{} (mapcat
                                     (fn [[v1-path group-id]]
                                       (for [v2-path (->v2-paths v1-path)]
                                         [v2-path group-id]))
                                     current-perms-set))
        new-v2-perms      (into [] (set/difference v2-perms-set current-perms-set))]
    (when (seq new-v2-perms)
      (t2.execute/query-one {:insert-into :permissions
                             :columns     [:object :group_id]
                             :values      new-v2-perms})))
  (t2.execute/query-one {:delete-from :permissions
                         :where [:or [:like :object [:literal "/data/db/%"]]
                                 [:like :object [:literal "/query/db/%"]]]}))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                           Quartz Scheduler Helpers                                             |
;;; +----------------------------------------------------------------------------------------------------------------+

(define-migration DeleteAbandonmentEmailTask
  (custom-migrations.util/with-temp-schedule! [scheduler]
    (qs/delete-trigger scheduler (triggers/key "metabase.task.abandonment-emails.trigger"))
    (qs/delete-job scheduler (jobs/key "metabase.task.abandonment-emails.job"))))

(define-migration FillJSONUnfoldingDefault
  (let [db-ids-to-not-update (->> (t2/query {:select [:id :details]
                                             :from   [:metabase_database]})
                                  ;; if json-unfolding is nil it's treated as if it were true
                                  ;; so we need to remove databases that have it set to false
                                  (filter (fn [{:keys [details]}]
                                            (when details
                                              (false? (:json-unfolding (json/decode+kw details))))))
                                  (map :id))
        field-ids-to-update  (->> (t2/query {:select [:f.id]
                                             :from   [[:metabase_field :f]]
                                             :join   [[:metabase_table :t] [:= :t.id :f.table_id]]
                                             :where  (if (seq db-ids-to-not-update)
                                                       [:and
                                                        [:not-in :t.db_id db-ids-to-not-update]
                                                        [:= :f.base_type "type/JSON"]]
                                                       [:= :f.base_type "type/JSON"])})
                                  (map :id))]
    (when (seq field-ids-to-update)
      (t2/query-one {:update :metabase_field
                     :set    {:json_unfolding true}
                     :where  [:in :metabase_field.id field-ids-to-update]}))))

(defn- update-legacy-field-refs-in-viz-settings [viz-settings]
  (let [old-to-new (fn [old]
                     (match/match-one old
                       ["ref" ref] ["ref" (match/match-one ref
                                            ["field-id" x] ["field" x nil]
                                            ["field-literal" x y] ["field" x {"base-type" y}]
                                            ["fk->" x y] (let [x (match/match-one x
                                                                   [_x0 x1] x1
                                                                   _ x)
                                                               y (match/match-one y
                                                                   [_y0 y1] y1
                                                                   _ y)]
                                                           ["field" y {:source-field x}])
                                            _ ref)]
                       _ old))]
    (m/update-existing viz-settings "column_settings" update-keys
                       (fn [k]
                         (-> k
                             json/decode
                             vec
                             old-to-new
                             json/encode)))))

(define-migration MigrateLegacyColumnSettingsFieldRefs
  (let [update! (fn [{:keys [id visualization_settings]}]
                  (t2/query-one {:update :report_card
                                 :set    {:visualization_settings visualization_settings}
                                 :where  [:= :id id]}))]
    (run! update! (eduction (keep (fn [{:keys [id visualization_settings]}]
                                    (let [parsed  (json/decode visualization_settings)
                                          updated (update-legacy-field-refs-in-viz-settings parsed)]
                                      (when (not= parsed updated)
                                        {:id                     id
                                         :visualization_settings (json/encode updated)}))))
                            (t2/reducible-query {:select [:id :visualization_settings]
                                                 :from   [:report_card]
                                                 :where  [:or
                                                          ;; these match legacy field refs in column_settings
                                                          [:like :visualization_settings "%ref\\\\\",[\\\\\"field-id%"]
                                                          [:like :visualization_settings "%ref\\\\\",[\\\\\"field-literal%"]
                                                          [:like :visualization_settings "%ref\\\\\",[\\\\\"fk->%"]
                                                          ;; MySQL with NO_BACKSLASH_ESCAPES disabled:
                                                          [:like :visualization_settings "%ref\\\\\\\",[\\\\\\\"field-id%"]
                                                          [:like :visualization_settings "%ref\\\\\\\",[\\\\\\\"field-literal%"]
                                                          [:like :visualization_settings "%ref\\\\\\\",[\\\\\\\"fk->%"]]})))))

(defn- update-legacy-field-refs-in-result-metadata [result-metadata]
  (let [old-to-new (fn [ref]
                     (match/match-one ref
                       ["field-id" x] ["field" x nil]
                       ["field-literal" x y] ["field" x {"base-type" y}]
                       ["fk->" x y] (let [x (match/match-one x
                                              [_x0 x1] x1
                                              _ x)
                                          y (match/match-one y
                                              [_y0 y1] y1
                                              _ y)]
                                      ["field" y {:source-field x}])
                       _ ref))]
    (->> result-metadata
         json/decode
         (map #(m/update-existing % "field_ref" old-to-new))
         json/encode)))

(define-migration MigrateLegacyResultMetadataFieldRefs
  (let [update! (fn [{:keys [id result_metadata]}]
                  (t2/query-one {:update :report_card
                                 :set    {:result_metadata result_metadata}
                                 :where  [:= :id id]}))]
    (run! update! (eduction (keep (fn [{:keys [id result_metadata]}]
                                    (let [updated (update-legacy-field-refs-in-result-metadata result_metadata)]
                                      (when (not= result_metadata updated)
                                        {:id                     id
                                         :result_metadata updated}))))
                            (t2/reducible-query {:select [:id :result_metadata]
                                                 :from   [:report_card]
                                                 :where  [:or
                                                          [:like :result_metadata "%field-id%"]
                                                          [:like :result_metadata "%field-literal%"]
                                                          [:like :result_metadata "%fk->%"]]})))))

(defn- remove-opts
  "Removes options from the `field_ref` options map. If the resulting map is empty, it's replaced it with nil."
  [field_ref & opts-to-remove]
  (match/match-one field_ref
    ["field" id opts] ["field" id (not-empty (apply dissoc opts opts-to-remove))]
    _ field_ref))

(defn- remove-join-alias-from-column-settings-field-refs [visualization_settings]
  (update visualization_settings "column_settings"
          (fn [column_settings]
            (into {}
                  (map (fn [[k v]]
                         (match/match-one (vec (json/decode k))
                           ["ref" ["field" id opts]]
                           [(json/encode ["ref" (remove-opts ["field" id opts] "join-alias")]) v]
                           _ [k v]))
                       column_settings)))))

(defn- add-join-alias-to-column-settings-refs [{:keys [visualization_settings result_metadata]}]
  (let [result_metadata        (json/decode result_metadata)
        visualization_settings (json/decode visualization_settings)
        column-key->metadata   (group-by #(-> (get % "field_ref")
                                              ;; like the FE's `getColumnKey` function, remove "join-alias",
                                              ;; "temporal-unit" and "binning" options from the field_ref
                                              (remove-opts "join-alias" "temporal-unit" "binning"))
                                         result_metadata)]
    (json/encode
     (update visualization_settings "column_settings"
             (fn [column_settings]
               (into {}
                     (mapcat (fn [[k v]]
                               (match/match-one (vec (json/decode k))
                                 ["ref" ["field" id opts]]
                                 (for [column-metadata (column-key->metadata ["field" id opts])
                                       ;; remove "temporal-unit" and "binning" options from the matching field refs,
                                       ;; but not "join-alias" as before.
                                       :let [field-ref (-> (get column-metadata "field_ref")
                                                           (remove-opts "temporal-unit" "binning"))]]
                                   [(json/encode ["ref" field-ref]) v])
                                 _ [[k v]]))
                             column_settings)))))))

(define-reversible-migration AddJoinAliasToVisualizationSettingsFieldRefs
  (let [update-one! (fn [{:keys [id visualization_settings] :as card}]
                      (let [updated (add-join-alias-to-column-settings-refs card)]
                        (when (not= visualization_settings updated)
                          (t2/query-one {:update :report_card
                                         :set    {:visualization_settings updated}
                                         :where  [:= :id id]}))))]
    (run! update-one! (t2/reducible-query {:select [:id :visualization_settings :result_metadata]
                                           :from   [:report_card]
                                           :where  [:and
                                                    [:or
                                                     [:= :query_type nil]
                                                     [:= :query_type "query"]]
                                                    [:or
                                                     [:like :visualization_settings "%ref\\\\\",[\\\\\"field%"]
                                                     ; MySQL with NO_BACKSLASH_ESCAPES disabled
                                                     [:like :visualization_settings "%ref\\\\\\\",[\\\\\\\"field%"]]
                                                    [:like :result_metadata "%join-alias%"]]})))
  (let [update! (fn [{:keys [id visualization_settings]}]
                  (let [updated (-> visualization_settings
                                    json/decode
                                    remove-join-alias-from-column-settings-field-refs
                                    json/encode)]
                    (when (not= visualization_settings updated)
                      (t2/query-one {:update :report_card
                                     :set    {:visualization_settings updated}
                                     :where  [:= :id id]}))))]
    (run! update! (t2/reducible-query {:select [:id :visualization_settings]
                                       :from   [:report_card]
                                       :where  [:and
                                                [:or
                                                 [:= :query_type nil]
                                                 [:= :query_type "query"]]
                                                [:or
                                                 [:like :visualization_settings "%ref\\\\\",[\\\\\"field%"]
                                                 [:like :visualization_settings "%ref\\\\\\\",[\\\\\\\"field%"]]
                                                [:like :visualization_settings "%join-alias%"]]}))))

(defn- update-card-row-on-downgrade-for-dashboard-tab
  [dashboard-id]
  (let [tab+cards (->> (t2/query {:select    [:report_dashboardcard.* [:dashboard_tab.position :tab_position]]
                                  :from      [:report_dashboardcard]
                                  :where     [:= :report_dashboardcard.dashboard_id dashboard-id]
                                  :left-join [:dashboard_tab [:= :dashboard_tab.id :report_dashboardcard.dashboard_tab_id]]})
                       (group-by :tab_position)
                       ;; sort by tab position
                       (sort-by first))
        cards->max-height (fn [cards] (apply max (map #(+ (:row %) (:size_y %)) cards)))]
    (loop [position+cards tab+cards
           next-tab-row   0]
      (when-let [[tab-pos cards] (first position+cards)]
        (if (zero? tab-pos)
          (recur (rest position+cards) (long (cards->max-height cards)))
          (do
            (t2/query {:update :report_dashboardcard
                       :set    {:row [:+ :row next-tab-row]}
                       :where  [:= :dashboard_tab_id (:dashboard_tab_id (first cards))]})
            (recur (rest position+cards) (long (+ next-tab-row (cards->max-height cards))))))))))

(define-reversible-migration DowngradeDashboardTab
  (log/info "No forward migration for DowngradeDashboardTab")
  (run! update-card-row-on-downgrade-for-dashboard-tab
        (eduction (map :dashboard_id) (t2/reducible-query {:select-distinct [:dashboard_id]
                                                           :from            [:dashboard_tab]}))))

(defn- destructure-revision-card-sizes
  "Perform the best effort to destructure card sizes in revision.
  The card in revision contains legacy field name and maybe even lacking fields."
  [card]
  {:size_x (or (get card :size_x)
               (get card :sizeX)
               4)
   :size_y (or (get card :size_y)
               (get card :sizeY)
               4)
   :row    (or (get card :row) 0)
   :col    (or (get card :col) 0)})

(defn- migrate-dashboard-grid-from-18-to-24
  "Mirror of the forward algorithm we have in sql."
  [card]
  (let [{:keys [row col size_x size_y]} (destructure-revision-card-sizes card)]
    ;; new_size_x = size_x + ((col + size_x + 1) // 3) - ((col + 1) // 3)
    ;; new_col = col + ((col + 1) // 3)
    ;; need to wrap it a try catch in case anything weird could go wrong, for example
    ;; sizes are string
    (try
      (merge
       (dissoc card :sizeX :sizeY) ;; remove those legacy keys if exists
       {:size_x (- (+ size_x
                      (quot (+ col size_x 1) 3))
                   (quot (inc col) 3))
        :col    (+ col (quot (inc col) 3))
        :size_y size_y
        :row    row})
      (catch Throwable _
        card))))

(defn- migrate-dashboard-grid-from-24-to-18
  "Mirror of the rollback algorithm we have in sql."
  [card]
  (let [{:keys [row col size_x size_y]} (destructure-revision-card-sizes card)]
    ;; new_size_x = size_x - ((size_x + col + 1) // 4 - (col + 1) // 4)
    ;; new_col = col - (col + 1) // 4
    (try
      (merge
       card
       {:size_x (if (= size_x 1)
                  1
                  (- size_x
                     (-
                      (quot (+ size_x col 1) 4)
                      (quot (inc col) 4))))
        :col    (- col (quot (inc col) 4))
        :size_y size_y
        :row    row})
      (catch Throwable _
        card))))

(define-reversible-migration RevisionDashboardMigrateGridFrom18To24
  (let [migrate! (fn [revision]
                   (let [object (json/decode+kw (:object revision))]
                     (when (seq (:cards object))
                       (t2/query {:update :revision
                                  :set {:object (json/encode (update object :cards #(map migrate-dashboard-grid-from-18-to-24 %)))}
                                  :where [:= :id (:id revision)]}))))]
    (run! migrate! (t2/reducible-query {:select [:*]
                                        :from   [:revision]
                                        :where  [:= :model "Dashboard"]})))
  (let [roll-back! (fn [revision]
                     (let [object (json/decode+kw (:object revision))]
                       (when (seq (:cards object))
                         (t2/query {:update :revision
                                    :set {:object (json/encode (update object :cards #(map migrate-dashboard-grid-from-24-to-18 %)))}
                                    :where [:= :id (:id revision)]}))))]
    (run! roll-back! (t2/reducible-query {:select [:*]
                                          :from   [:revision]
                                          :where  [:= :model "Dashboard"]}))))

(define-migration RevisionMigrateLegacyColumnSettingsFieldRefs
  (let [update-one! (fn [{:keys [id object]}]
                      (let [object  (json/decode object)
                            updated (update object "visualization_settings" update-legacy-field-refs-in-viz-settings)]
                        (when (not= updated object)
                          (t2/query-one {:update :revision
                                         :set    {:object (json/encode updated)}
                                         :where  [:= :id id]}))))]
    (run! update-one! (t2/reducible-query {:select [:id :object]
                                           :from   [:revision]
                                           :where  [:and
                                                    [:= :model "Card"]
                                                    [:or
                                                     ;; these match legacy field refs in column_settings
                                                     [:like :object "%ref\\\\\",[\\\\\"field-id%"]
                                                     [:like :object "%ref\\\\\",[\\\\\"field-literal%"]
                                                     [:like :object "%ref\\\\\",[\\\\\"fk->%"]
                                                     ;; MySQL with NO_BACKSLASH_ESCAPES disabled:
                                                     [:like :object "%ref\\\\\\\",[\\\\\\\"field-id%"]
                                                     [:like :object "%ref\\\\\\\",[\\\\\\\"field-literal%"]
                                                     [:like :object "%ref\\\\\\\",[\\\\\\\"fk->%"]]]}))))

(define-reversible-migration RevisionAddJoinAliasToColumnSettingsFieldRefs
  ;; This migration is essentially the same as `AddJoinAliasToColumnSettingsFieldRefs`, but for card revisions.
  ;; We can't use the same migration because cards in the revision table don't always have `result_metadata`.
  ;; So instead, we use the join aliases from card's `dataset_query` to create field refs in visualization_settings.
  ;; There will inevitably be extra entries in visualization_settings.column_settings that don't match field refs in result_metadata, but that's ok.
  (let [add-join-aliases
        (fn [card]
          (let [join-aliases (->> (get-in card ["dataset_query" "query" "joins"])
                                  (map #(get % "alias"))
                                  set)]
            (if (seq join-aliases)
              (update (get card "visualization_settings") "column_settings"
                      (fn [column_settings]
                        (let [copies-with-join-alias (into {}
                                                           (mapcat (fn [[k v]]
                                                                     (match/match-one (vec (json/decode k))
                                                                       ["ref" ["field" id opts]]
                                                                       (for [alias join-aliases]
                                                                         [(json/encode ["ref" ["field" id (assoc opts "join-alias" alias)]]) v])
                                                                       _ '()))
                                                                   column_settings))]
                          ;; existing column settings should take precedence over the copies in case there is a conflict
                          (merge copies-with-join-alias column_settings))))
              card)))
        update-one!
        (fn [revision]
          (let [card (json/decode (:object revision))]
            (when (not= (get card "query_type") "native") ; native queries won't have join aliases, so we can exclude them straight away
              (let [updated (add-join-aliases card)]
                (when (not= updated (get "visualization_settings" card))
                  (t2/query {:update :revision
                             :set {:object (json/encode (assoc card "visualization_settings" updated))}
                             :where [:= :id (:id revision)]}))))))]
    (run! update-one! (t2/reducible-query {:select [:*]
                                           :from   [:revision]
                                           :where  [:and
                                                    ;; only include cards with field refs in column_settings
                                                    [:or
                                                     [:like :object "%ref\\\\\",[\\\\\"field%"]
                                                     [:like :object "%ref\\\\\\\",[\\\\\\\"field%"]]
                                                    ;; only include cards with joins
                                                    [:like :object "%joins%"]
                                                    [:= :model "Card"]]})))
  ;; Reverse migration
  (let [update-one!
        (fn [revision]
          (let [card (json/decode (:object revision))]
            (when (not= (get card "query_type") "native")
              (let [viz-settings (get card "visualization_settings")
                    updated      (remove-join-alias-from-column-settings-field-refs viz-settings)]
                (when (not= updated viz-settings)
                  (t2/query {:update :revision
                             :set {:object (json/encode (assoc card "visualization_settings" updated))}
                             :where [:= :id (:id revision)]}))))))]
    (run! update-one! (t2/reducible-query {:select [:*]
                                           :from   [:revision]
                                           :where  [:and
                                                    [:or
                                                     [:like :object "%ref\\\\\",[\\\\\"field%"]
                                                     [:like :object "%ref\\\\\\\",[\\\\\\\"field%"]]
                                                    [:like :object "%join-alias%"]
                                                    [:= :model "Card"]]}))))

(define-migration MigrateLegacyDashboardCardColumnSettingsFieldRefs
  (let [update-one! (fn [{:keys [id visualization_settings]}]
                      (let [parsed  (json/decode visualization_settings)
                            updated (update-legacy-field-refs-in-viz-settings parsed)]
                        (when (not= parsed updated)
                          (t2/query-one {:update :report_dashboardcard
                                         :set    {:visualization_settings (json/encode updated)}
                                         :where  [:= :id id]}))))]
    (run! update-one! (t2/reducible-query
                       {:select [:id :visualization_settings]
                        :from   [:report_dashboardcard]
                        :where  [:and
                                 [:<> :card_id nil]
                                 [:or
                                  ;; these match legacy field refs in column_settings
                                  [:like :visualization_settings "%ref\\\\\",[\\\\\"field-id%"]
                                  [:like :visualization_settings "%ref\\\\\",[\\\\\"field-literal%"]
                                  [:like :visualization_settings "%ref\\\\\",[\\\\\"fk->%"]
                                  ;; MySQL with NO_BACKSLASH_ESCAPES disabled:
                                  [:like :visualization_settings "%ref\\\\\\\",[\\\\\\\"field-id%"]
                                  [:like :visualization_settings "%ref\\\\\\\",[\\\\\\\"field-literal%"]
                                  [:like :visualization_settings "%ref\\\\\\\",[\\\\\\\"fk->%"]]]}))))

(define-reversible-migration AddJoinAliasToDashboardCardColumnSettingsFieldRefs
  (let [update-one! (fn [{:keys [id visualization_settings result_metadata]}]
                      (let [updated (add-join-alias-to-column-settings-refs {:visualization_settings visualization_settings
                                                                             :result_metadata        result_metadata})]
                        (when (not= visualization_settings updated)
                          (t2/query-one {:update :report_dashboardcard
                                         :set    {:visualization_settings updated}
                                         :where  [:= :id id]}))))]
    (run! update-one! (t2/reducible-query {:select [:dc.id :dc.visualization_settings :c.result_metadata]
                                           :from   [[:report_card :c]]
                                           :join   [[:report_dashboardcard :dc] [:= :dc.card_id :c.id]]
                                           :where  [:and
                                                    [:or
                                                     [:= :c.query_type nil]
                                                     [:= :c.query_type "query"]]
                                                    [:or
                                                     [:like :dc.visualization_settings "%ref\\\\\",[\\\\\"field%"]
                                                     ; MySQL with NO_BACKSLASH_ESCAPES disabled
                                                     [:like :dc.visualization_settings "%ref\\\\\\\",[\\\\\\\"field%"]]
                                                    [:like :c.result_metadata "%join-alias%"]]})))
  (let [update! (fn [{:keys [id visualization_settings]}]
                  (let [parsed  (json/decode visualization_settings)
                        updated (remove-join-alias-from-column-settings-field-refs parsed)]
                    (when (not= parsed updated)
                      (t2/query-one {:update :report_dashboardcard
                                     :set    {:visualization_settings (json/encode updated)}
                                     :where  [:= :id id]}))))]
    (run! update! (t2/reducible-query {:select [:dc.id :dc.visualization_settings]
                                       :from   [[:report_card :c]]
                                       :join   [[:report_dashboardcard :dc] [:= :dc.card_id :c.id]]
                                       :where  [:and
                                                [:or
                                                 [:= :c.query_type nil]
                                                 [:= :c.query_type "query"]]
                                                [:or
                                                 [:like :dc.visualization_settings "%ref\\\\\",[\\\\\"field%"]
                                                 [:like :dc.visualization_settings "%ref\\\\\\\",[\\\\\\\"field%"]]
                                                [:like :dc.visualization_settings "%join-alias%"]]}))))

(define-migration RevisionMigrateLegacyDashboardCardColumnSettingsFieldRefs
  (let [update-one! (fn [{:keys [id object]}]
                      (let [object  (json/decode object)
                            updated (update object "cards" (fn [cards]
                                                             (map #(update % "visualization_settings" update-legacy-field-refs-in-viz-settings) cards)))]
                        (when (not= updated object)
                          (t2/query-one {:update :revision
                                         :set    {:object (json/encode updated)}
                                         :where  [:= :id id]}))))]
    (run! update-one! (t2/reducible-query {:select [:id :object]
                                           :from   [:revision]
                                           :where  [:and
                                                    [:= :model "Dashboard"]
                                                    [:or
                                                     ;; these match legacy field refs in column_settings
                                                     [:like :object "%ref\\\\\",[\\\\\"field-id%"]
                                                     [:like :object "%ref\\\\\",[\\\\\"field-literal%"]
                                                     [:like :object "%ref\\\\\",[\\\\\"fk->%"]
                                                     ;; MySQL with NO_BACKSLASH_ESCAPES disabled:
                                                     [:like :object "%ref\\\\\\\",[\\\\\\\"field-id%"]
                                                     [:like :object "%ref\\\\\\\",[\\\\\\\"field-literal%"]
                                                     [:like :object "%ref\\\\\\\",[\\\\\\\"fk->%"]]]}))))

(define-reversible-migration RevisionAddJoinAliasToDashboardCardColumnSettingsFieldRefs
  (let [add-join-aliases
        (fn [dashcard]
          (if-let [{:keys [dataset_query]} (t2/query-one {:select [:dataset_query]
                                                          :from   [:report_card]
                                                          :where  [:and
                                                                   [:or
                                                                    ;; native queries won't have join aliases, so we can exclude them
                                                                    [:= :query_type nil]
                                                                    [:= :query_type "query"]]
                                                                   [:= :id (get dashcard "card_id")]
                                                                   ;; only include cards with joins
                                                                   [:like :dataset_query "%joins%"]]})]
            (if-let [join-aliases (->> (get-in (json/decode dataset_query) ["query" "joins"])
                                       (map #(get % "alias"))
                                       set
                                       seq)]
              (m/update-existing-in dashcard ["visualization_settings" "column_settings"]
                                    (fn [column_settings]
                                      (let [copies-with-join-alias (into {}
                                                                         (mapcat (fn [[k v]]
                                                                                   (match/match-one (vec (json/decode k))
                                                                                     ["ref" ["field" id opts]]
                                                                                     (for [alias join-aliases]
                                                                                       [(json/encode ["ref" ["field" id (assoc opts "join-alias" alias)]]) v])
                                                                                     _ '()))
                                                                                 column_settings))]
                                        ;; existing column settings should take precedence over the copies in case there is a conflict
                                        (merge copies-with-join-alias column_settings))))
              dashcard)
            dashcard))
        update-one!
        (fn [revision]
          (let [dashboard (json/decode (:object revision))
                updated   (update dashboard "cards" (fn [dashcards]
                                                      (map add-join-aliases dashcards)))]
            (when (not= updated dashboard)
              (t2/query {:update :revision
                         :set    {:object (json/encode updated)}
                         :where  [:= :id (:id revision)]}))))]
    (run! update-one! (t2/reducible-query {:select [:*]
                                           :from   [:revision]
                                           :where  [:and
                                                    [:= :model "Dashboard"]
                                                    ;; only include cards with field refs in column_settings
                                                    [:or
                                                     [:like :object "%ref\\\\\",[\\\\\"field%"]
                                                     [:like :object "%ref\\\\\\\",[\\\\\\\"field%"]]]})))
  ;; Reverse migration
  (let [update-one!
        (fn [revision]
          (let [dashboard (json/decode (:object revision))
                updated   (update dashboard "cards"
                                  (fn [dashcards]
                                    (map #(update % "visualization_settings" remove-join-alias-from-column-settings-field-refs)
                                         dashcards)))]
            (when (not= updated dashboard)
              (t2/query {:update :revision
                         :set    {:object (json/encode updated)}
                         :where  [:= :id (:id revision)]}))))]
    (run! update-one! (t2/reducible-query {:select [:*]
                                           :from   [:revision]
                                           :where  [:and
                                                    [:= :model "Dashboard"]
                                                    [:or
                                                     [:like :object "%ref\\\\\",[\\\\\"field%"]
                                                     [:like :object "%ref\\\\\\\",[\\\\\\\"field%"]]
                                                    [:like :object "%join-alias%"]]}))))

(define-reversible-migration MigrateDatabaseOptionsToSettings
  (let [update-one! (fn [{:keys [id settings options]}]
                      (let [stored       settings
                            settings     (encrypted-json-out settings)
                            options      (json-out options true)
                            new-settings (encrypted-json-in stored (merge settings options))]
                        (t2/query {:update :metabase_database
                                   :set    {:settings new-settings}
                                   :where  [:= :id id]})))]
    (run! update-one! (t2/reducible-query {:select [:id :settings :options]
                                           :from   [:metabase_database]
                                           :where  [:and
                                                    [:not= :options ""]
                                                    [:not= :options "{}"]
                                                    [:not= :options nil]]})))
  (let [rollback-one! (fn [{:keys [id settings options]}]
                        (let [stored   settings
                              settings (encrypted-json-out settings)
                              options  (json-out options true)]
                          (when (some? (:persist-models-enabled settings))
                            (t2/query {:update :metabase_database
                                       :set    {:options (json/encode (select-keys settings [:persist-models-enabled]))
                                                :settings (encrypted-json-in stored (dissoc settings :persist-models-enabled))}
                                       :where  [:= :id id]}))))]
    (run! rollback-one! (t2/reducible-query {:select [:id :settings :options]
                                             :from   [:metabase_database]}))))

;;; Fix click through migration

(defn- fix-click-through
  "Fixes click behavior settings on dashcards, returns nil if no fix available. Format changed from:

  `{... click click_link_template ...}` to `{... click_behavior { type linkType linkTemplate } ...}`

  at the top level and
  {... view_as link_template link_text ...} to `{ ... click_behavior { type linkType linkTemplate linkTextTemplate } ...}`

  at the column_settings level. Scours the card to find all click behavior, reshapes it, and deep merges it into the
  reshapen dashcard.  scour for all links in the card, fixup the dashcard and then merge in any new click_behaviors
  from the card. See extensive tests for different scenarios.

  We are in a migration so this returns nil if there is nothing to do so that it is filtered and we aren't running sql
  statements that are replacing data for no purpose.

  Merging the following click behaviors in order (later merges on top of earlier):
  - fixed card click behavior
  - fixed dash click behavior
  - existing new style dash click behavior"
  [{id :id card :card_visualization dashcard :dashcard_visualization}]
  (let [remove-nil-keys (fn [m]
                          (into {} (remove #(nil? (val %)) m)))
        existing-fixed  (fn [settings]
                          (-> settings
                              (m/update-existing "column_settings"
                                                 (fn [column_settings]
                                                   (m/map-vals
                                                    #(select-keys % ["click_behavior"])
                                                    column_settings)))
                              ;; select click behavior top level and in column settings
                              (select-keys ["column_settings" "click_behavior"])
                              (remove-nil-keys)))
        fix-top-level   (fn [toplevel]
                          (if (= (get toplevel "click") "link")
                            (assoc toplevel
                                   ;; add new shape top level
                                   "click_behavior"
                                   {"type"         (get toplevel "click")
                                    "linkType"     "url"
                                    "linkTemplate" (get toplevel "click_link_template")})
                            toplevel))
        fix-cols        (fn [column-settings]
                          (reduce-kv
                           (fn [m col field-settings]
                             (assoc m col
                                    ;; add the click stuff under the new click_behavior entry or keep the
                                    ;; field settings as is
                                    (if (and (= (get field-settings "view_as") "link")
                                             (contains? field-settings "link_template"))
                                      ;; remove old shape and add new shape under click_behavior
                                      (assoc field-settings
                                             "click_behavior"
                                             {"type"             (get field-settings "view_as")
                                              "linkType"         "url"
                                              "linkTemplate"     (get field-settings "link_template")
                                              "linkTextTemplate" (get field-settings "link_text")})
                                      field-settings)))
                           {}
                           column-settings))
        fixed-card      (-> (if (contains? dashcard "click")
                              (dissoc card "click_behavior") ;; throw away click behavior if dashcard has click
                              ;; behavior added
                              (fix-top-level card))
                            (update "column_settings" fix-cols) ;; fix columns and then select only the new shape from
                            ;; the settings tree
                            existing-fixed)
        fixed-dashcard  (update (fix-top-level dashcard) "column_settings" fix-cols)
        final-settings  (match/replace-all (m/deep-merge fixed-card fixed-dashcard (existing-fixed dashcard))
                          ;; remove nils and empty maps _AFTER_ deep merging so that the shapes are
                          ;; uniform. otherwise risk not fully clobbering an underlying form if the one going on top
                          ;; doesn't have link text
                          #'map? (m/filter-vals #(if (seqable? %)
                                                   ;; remove keys with empty maps. must be bottom-up (replace-all)
                                                   (seq %)
                                                   ;; remove nils
                                                   (some? %))
                                                &match))]
    (when (not= final-settings dashcard)
      {:id                     id
       :visualization_settings final-settings})))

(defn- parse-to-json [& ks]
  (fn [x]
    (reduce #(update %1 %2 json/decode)
            x
            ks)))

;; This was previously a data migration, hence the metadata. The metadata is unused but potentially useful
;; as documentation.
(defn- migrate-click-through!
  {:author "dpsutton"
   :added  "0.38.1"
   :doc    "Migration of old 'custom drill-through' to new 'click behavior'; see #15014"}
  []
  (transduce (comp (map (parse-to-json :card_visualization :dashcard_visualization))
                   (map fix-click-through)
                   (filter :visualization_settings))
             (completing
              (fn [_ {:keys [id visualization_settings]}]
                (t2/update! :report_dashboardcard :id id
                            {:visualization_settings (json/encode visualization_settings)})))
             nil
             ;; flamber wrote a manual postgres migration that this faithfully recreates: see
             ;; https://github.com/metabase/metabase/issues/15014
             (t2/query {:select [:dashcard.id
                                 [:card.visualization_settings :card_visualization]
                                 [:dashcard.visualization_settings :dashcard_visualization]]
                        :from   [[:report_dashboardcard :dashcard]]
                        :join   [[:report_card :card] [:= :dashcard.card_id :card.id]]
                        :where  [:or
                                 [:like
                                  :card.visualization_settings "%\"link_template\":%"]
                                 [:like
                                  :card.visualization_settings "%\"click_link_template\":%"]
                                 [:like
                                  :dashcard.visualization_settings "%\"link_template\":%"]
                                 [:like
                                  :dashcard.visualization_settings "%\"click_link_template\":%"]]})))

(define-migration MigrateClickThrough
  (migrate-click-through!))

;;; Removing admin from group mapping migration

(defn- raw-setting
  "Get raw setting directly from DB.
  For some reasons during data-migration [[metabase.settings.models.setting/get]] return the default value defined in
  [[metabase.settings.models.setting/defsetting]] instead of value from Setting table."
  [k]
  (t2/select-one-fn :value :setting :key (name k)))

(defn- remove-admin-group-from-mappings-by-setting-key!
  [mapping-setting-key]
  (let [admin-group-id (t2/select-one-pk :permissions_group :name "Administrators")
        mapping        (try
                         (json/decode (raw-setting mapping-setting-key))
                         (catch Exception _e
                           {}))]
    (when-not (empty? mapping)
      (t2/update! :setting {:key (name mapping-setting-key)}
                  {:value
                   (->> mapping
                        (map (fn [[k v]] [k (filter #(not= admin-group-id %) v)]))
                        (into {})
                        json/encode)}))))

(defn- migrate-remove-admin-from-group-mapping-if-needed
  {:author "qnkhuat"
   :added  "0.43.0"
   :doc    "In the past we have a setting to disable group sync for admin group when using SSO or LDAP, but it's broken
            and haven't really worked (see #13820).
            In #20991 we remove this option entirely and make sync for admin group just like a regular group.
            But on upgrade, to make sure we don't unexpectedly begin adding or removing admin users:
              - for LDAP, if the `ldap-sync-admin-group` toggle is disabled, we remove all mapping for the admin group
              - for SAML, JWT, we remove all mapping for admin group, because they were previously never being synced
            if `ldap-sync-admin-group` has never been written, getting raw-setting will return a `nil`, and nil could
            also be interpreted as disabled. so checking `(not= x \"true\")` is safer than `(= x \"false\")`."}
  []
  (when (not= (raw-setting :ldap-sync-admin-group) "true")
    (remove-admin-group-from-mappings-by-setting-key! :ldap-group-mappings))
  ;; sso are enterprise feature but we still run this even in OSS in case a customer
  ;; have switched from enterprise -> SSO and still have this mapping in Setting table
  (remove-admin-group-from-mappings-by-setting-key! :jwt-group-mappings)
  (remove-admin-group-from-mappings-by-setting-key! :saml-group-mappings))

(define-migration MigrateRemoveAdminFromGroupMappingIfNeeded
  (migrate-remove-admin-from-group-mapping-if-needed))

(defn- db-type->to-unified-columns
  "Each unified column is 3 items sequence [table-name, column-name, is-nullable?]"
  [db-type]
  (let [query (case db-type
                :postgres {:select [:table_name :column_name :is_nullable]
                           :from   [:information_schema.columns]
                           :where  [:and
                                    [:= :data_type "timestamp without time zone"]
                                    [:= :table_schema [:current_schema]]
                                    [:= :table_catalog [:current_database]]]}

                :mysql    {:select [:table_name :column_name :is_nullable]
                           :from   [:information_schema.columns]
                           :where  [:and
                                    [:= :data_type "datetime"]
                                    [:= :table_schema [:database]]]}
                :h2      {:select [:table_name :column_name :is_nullable]
                          :from   [:information_schema.columns]
                          :where  [:= :data_type "TIMESTAMP"]})]
    (->> (t2/query query)
         (map #(update-vals % (comp keyword lower-case-en)))
         (remove (fn [{:keys [table_name]}]
                   ;; databasechangelog_first_run copies the changelog's dateexecuted, so it keeps the same type
                   (or (#{:databasechangelog :databasechangeloglock :databasechangelog_first_run} table_name)
                       ;; excludes views
                       (str/starts-with? (name table_name) "v_"))))
         (map #(update % :is_nullable (fn [x] (= :yes x))))
         (map (juxt :table_name :column_name :is_nullable)))))

(defn- db-type*
  "Like [[metabase.app-db.connection/db-type]] but distinguishes between mysql and mariadb."
  []
  (if (mdb.connection/mariadb?)
    :mariadb
    (mdb.connection/db-type)))

(defn- alter-table-column-type-sql
  [table column ttype nullable?]
  (let [ttype (name ttype)]
    (case (db-type*)
      :postgres
      (format "ALTER TABLE \"%s\" ALTER COLUMN \"%s\" TYPE %s USING (\"%s\"::%s), ALTER COLUMN %s %s"
              table column ttype column ttype column (if nullable? "DROP NOT NULL" "SET NOT NULL"))

      :mysql
      (format "ALTER TABLE `%s` MODIFY `%s` %s %s"
              table column ttype (if nullable? "NULL" "NOT NULL"))

      ;; maridb will automatically add extra on update set current_timestamp if you don't have a default value for not
      ;; nullable columns.
      ;; We don't want this property for created_at columns. so adding a default value here to avoid that default extra
      :mariadb
      (format "ALTER TABLE `%s` MODIFY `%s` %s %s"
              table column ttype (if nullable? "NULL" "NOT NULL DEFAULT CURRENT_TIMESTAMP"))

      :h2
      (format "ALTER TABLE \"%s\" ALTER COLUMN \"%s\" %s %s"
              (upper-case-en table) (upper-case-en column) ttype (if nullable? "NULL" "NOT NULL")))))

(defn- unify-time-column-type!
  [direction]
  (let [db-type        (mdb.connection/db-type)
        columns        (db-type->to-unified-columns db-type)
        timestamp-type (case db-type
                         (:postgres :h2) "TIMESTAMP WITH TIME ZONE"
                         :mysql          "TIMESTAMP(6)")
        datetime-type (case db-type
                        (:postgres :h2) "TIMESTAMP WITHOUT TIME ZONE"
                        :mysql          "DATETIME")
        target-type    (case direction
                         :up timestamp-type
                         :down datetime-type)]
    (doseq [[table column nullable?] columns
            ;; core_user.updated_at is referenced in a view in postgres, and PG doesn't allow changing column types if a
            ;; view depends on it. so we need to drop the view before changing the type, then re-create it again
            :let [is-pg-specical-case? (= [db-type table column]
                                          [:postgres :core_user :updated_at])]]
      (when is-pg-specical-case?
        (t2/query ["DROP VIEW IF EXISTS v_users;"]))
      (t2/query [(alter-table-column-type-sql (name table) (name column) target-type nullable?)])
      (when is-pg-specical-case?
        (t2/query [(slurp (io/resource "migrations/instance_analytics_views/users/v1/postgres-users.sql"))])))))

(define-reversible-migration UnifyTimeColumnsType
  (unify-time-column-type! :up)
  (unify-time-column-type! :down))

(defn- partition-by-size
  "The `[id json]` pairs `revisions` in consecutive groups whose JSON adds up to at most two million characters, or a
  single pair whose JSON alone is larger, so that no UPDATE outgrows MySQL's and MariaDB's `max_allowed_packet`."
  [revisions]
  (lazy-seq
   (when (seq revisions)
     (let [sizes (reductions + (map (comp count second) revisions))
           n     (max 1 (count (take-while #(<= % 2000000) sizes)))]
       (cons (take n revisions) (partition-by-size (drop n revisions)))))))

(defn- update-card-revision-objects!
  "Replace the object of every Card revision whose JSON holds a non-null `json-key` with `f` applied to it, reading and
  updating the candidate revisions in batches, so that no cursor stays open while one is written and no statement grows
  too large."
  [json-key f]
  (doseq [ids (partition-all 1000 (map :id (t2/query {:select   [:id]
                                                      :from     [:revision]
                                                      :where    [:and
                                                                 [:= :model "Card"]
                                                                 [:like :object (str "%\"" (name json-key) "\"%")]]
                                                      :order-by [:id]})))
          revisions (partition-by-size
                     (for [{:keys [id object]} (t2/query {:select [:id :object] :from [:revision] :where [:in :id ids]})
                           :let [object (json/decode+kw object)]
                           :when (some? (get object json-key))]
                       [id (json/encode (f object))]))]
    (t2/query {:update :revision
               :set    {:object (into [:case] (mapcat (fn [[id object]] [[:= :id id] object])) revisions)}
               :where  [:in :id (mapv first revisions)]})))

(define-reversible-migration CardRevisionAddType
  (update-card-revision-objects! :dataset (fn [object]
                                            (assoc object :type (if (:dataset object) "model" "question"))))
  (update-card-revision-objects! :type (fn [object]
                                         (-> object
                                             (assoc :dataset (= (:type object) "model"))
                                             (dissoc :type)))))

(define-migration DeleteScanFieldValuesTriggerForDBThatTurnItOff
  ;; If you config scan field values for a DB to either "Only when adding a new filter widget" or "Never, I’ll do this manually if I need to"
  ;; then we shouldn't schedule a trigger for scan field values. Turns out it wasn't like that since forever, so we need
  ;; this migraiton to remove triggers for any existing DB that have this option on.
  ;; See #40715
  (custom-migrations.util/with-temp-schedule! [scheduler]
    (when-let [;; find all dbs which are configured not to scan field values
               dbs (seq (filter #(and (-> % :details encrypted-json-out :let-user-control-scheduling)
                                      (false? (:is_full_sync %)))
                                (t2/select :metabase_database)))]
      (doseq [db dbs]
        (qs/delete-trigger scheduler (triggers/key (format "metabase.task.update-field-values.trigger.%d" (:id db)))))
      ;; use the table, not model/Database because we don't want to trigger the hooks
      (t2/update! :metabase_database :id [:in (map :id dbs)] {:cache_field_values_schedule nil}))))

(defn- internal-user-exists? []
  (pos? (first (vals (t2/query-one {:select [[[:count :*]]] :from :core_user :where [:= :id config/internal-mb-user-id]})))))

(define-migration CreateInternalUser
  ;; the internal user may have been created in a previous version for Metabase Analytics, so don't add it again if it
  ;; exists already. It has no password: it is inactive and can never log in, and a password would be copied into
  ;; `auth_identity` bare by the v58 SQL changesets.
  (when (not (internal-user-exists?))
    (let [user {;; we insert the internal user ID directly because it's
                ;; deliberately high enough to not conflict with any other
                :id               config/internal-mb-user-id
                :password_salt    nil
                :password         nil
                :email            "internal@metabase.com"
                :first_name       "Metabase"
                :locale           nil
                :last_login       nil
                :is_active        false
                :settings         nil
                :type             "internal"
                :is_qbnewb        true
                :updated_at       nil
                :reset_triggered  nil
                :is_superuser     false
                :login_attributes nil
                :reset_token      nil
                :last_name        "Internal"
                :date_joined      [:now]
                :sso_source       nil
                :is_datasetnewb   true}]
      (t2/query {:insert-into :core_user :values [user]}))
    (let [all-users-id (first (vals (t2/query-one {:select [:id] :from :permissions_group :where [:= :name "All Users"]})))
          perms-group  {:user_id config/internal-mb-user-id :group_id all-users-id}]
      (t2/query {:insert-into :permissions_group_membership :values [perms-group]}))))

(defn- load-edn
  "Loads edn from an EDN file. Parses values tagged with #t into the appropriate `java.time` class"
  [file-name]
  (with-open [r (io/reader (io/resource file-name))]
    (edn/read {:readers {'t u.date/parse}} (java.io.PushbackReader. r))))

(defn- no-user?
  "If there is a user that is not the internal user, we know it's not a fresh install."
  []
  (zero? (first (vals (t2/query-one {:select [[[:count :*]]] :from :core_user :where [:not= :id config/internal-mb-user-id]})))))

(defn- no-db?
  "We check there is no database is not present, because the sample database could have been installed from a previous version and be out of
  date. In that (rare) case we will be conservative and not add the sample content."
  []
  (nil? (t2/query-one {:select [:*] :from :metabase_database})))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *create-sample-content*
  "If true, we create sample content in the `CreateSampleContent` migration. This is bound to false sometimes in
   load-from-h2, during serialization load, and in some tests because the sample content makes tests slow enough to
   cause timeouts."
  true)

(define-migration CreateSampleContent)
;; Does nothing. This is left in so we do not alter the liquibase migration history. See: [[CreateSampleContentV2]].

(defn- replace-temporals [v]
  (if (isa? (type v) java.time.temporal.Temporal)
    [:now]
    v))

(defn- table-name->rows [data table-name]
  (->> (get data table-name)
       ;; We sort the rows by id and remove them so that auto-incrementing ids are
       ;; generated in the same order. We can't insert the ids directly in H2 without
       ;; creating sequences for all the generated id columns.
       (sort-by :id)
       (map (fn [row] (-> row
                          (update-vals replace-temporals)
                          (dissoc :id))))))

(define-migration CreateSampleContentV2
  ;; Adds sample content to a fresh install. Adds curate permissions to the collection for the 'All Users' group.
  (when *create-sample-content*
    (when (and (config/load-sample-content?)
               (not (config/config-bool :mb-enable-test-endpoints)) ; skip sample content for e2e tests to avoid coupling the tests to the contents
               (no-user?)
               (no-db?))
      (let [table-name->raw-rows (load-edn "sample-content.edn")
            example-dashboard-id  1
            example-collection-id 2 ;; trash collection is 1
            expected-sample-db-id 1
            dbs                   (map #(update % :details encryption/maybe-encrypt)
                                       (table-name->rows table-name->raw-rows :metabase_database))
            _                     (t2/query {:insert-into :metabase_database :values dbs})
            db-ids                (set (map :id (t2/query {:select :id :from :metabase_database})))]
        ;; If that did not succeed in creating the metabase_database rows we could be reusing a database that
        ;; previously had rows in it even if there are no users. in this rare care we delete the metabase_database rows
        ;; and do nothing else, to be safe.
        (if (not= db-ids #{expected-sample-db-id})
          (when (seq db-ids)
            (t2/query {:delete-from :metabase_database :where [:in :id db-ids]}))
          (do (doseq [table-name [:collection
                                  :metabase_table
                                  :metabase_field
                                  :report_card
                                  :parameter_card
                                  :report_dashboard
                                  :dashboard_tab
                                  :report_dashboardcard
                                  :dashboardcard_series
                                  :permissions_group
                                  :data_permissions
                                  :dimension]]
                (when-let [values (seq (table-name->rows table-name->raw-rows table-name))]
                  (t2/query {:insert-into table-name :values values})))
              (let [group-id (:id (t2/query-one {:select :id :from :permissions_group :where [:= :name "All Users"]}))]
                (t2/query {:insert-into :permissions
                           :values      [{:object        (format "/collection/%s/" example-collection-id)
                                          :group_id      group-id
                                          :perm_type     "perms/collection-access"
                                          :perm_value    "read-and-write"
                                          :collection_id example-collection-id}]}))
              ;; `example-dashboard-id` is encrypted at rest (`:setter :none` defaults to `:when-encryption-key-set`)
              (t2/query {:insert-into :setting
                         :values      [{:key   "example-dashboard-id"
                                        :value (encryption/maybe-encrypt (str example-dashboard-id))}]})))))))

(comment
  ;; How to create `resources/sample-content.edn` used in `CreateSampleContent`
  ;; We know this won't work for binning on a computed column, there may be other limitations as well.
  ;; -----------------------------------------------------------------------------
  ;; Check out a fresh metabase instance on the branch of the major version you're targeting,
  ;; and without the :ee alias so instance analytics content is not created.
  ;; 1. create a collection with dashboards, or import one with (metabase.cmd/import "<path>")
  ;; 2. execute the following to spit out the collection to an EDN file:

  (defn- pretty-spit [file-name data]
    (with-open [writer (io/writer file-name)]
      (binding [*out* writer]
        ;; REPL recipe in (comment): pprints EDN into a file writer, not the console
        #_{:clj-kondo/ignore [:discouraged-var]}
        (pprint/pprint data))))

  (defn gather-sample-coll-edn-data []
    (let [columns-to-remove [:view_count]]
      (into {}
            (for [table-name [:collection
                              :metabase_database
                              :metabase_table
                              :metabase_field
                              :report_dashboard
                              :report_dashboardcard
                              :report_card
                              :parameter_card
                              :dashboard_tab
                              :dashboardcard_series
                              :data_permissions
                              :dimension]
                  :let [query (cond-> {:select [:*] :from table-name}
                                (= table-name :collection) (assoc :where [:and
                                                                          ;; exclude the analytics namespace
                                                                          [:= :namespace nil]
                                                                          ;; exclude personal collections
                                                                          [:= :personal_owner_id nil]]))]]
              [table-name (->> (t2/query query)
                               (map (fn [x] (into {} (apply dissoc x columns-to-remove))))
                               (remove (fn [x] (and (= table-name :collection)
                                                    (= (:type x)
                                                       ;; avoid requiring [[metabase.collections.models.collection]] in
                                                       ;; this namespace to deter others using it in migrations
                                                       #_{:clj-kondo/ignore [:unresolved-namespace]}
                                                       metabase.collections.models.collection/trash-collection-type))))
                               (sort-by :id))]))))

  (pretty-spit (gather-sample-coll-edn-data)
               "resources/sample-content.edn"))
;; (make sure there's no other content in the file)
;; 3. update the EDN file:
;; - add any columns that need removing to `columns-to-remove` above (use your common sense and list anything that
;;   shouldn't be carried into new instances), and create the EDN file again
;; - replace the database details and dbms_version with placeholders e.g. "{}" to make sure they are replaced
;; - if you have created content manually, find-replace :creator_id <your user-id> with :creator_id 13371338 (the internal user ID)
;; - replace metabase_version "<version>" with metabase_version nil
;; - you'll likely need to update the sample collection's :is_sample attribute to be `true`

;; -----------------------------------------------------------------------------

;; This was renamed to TruncateAuditTables, so we need to delete the old job & trigger
(define-migration DeleteTruncateAuditLogTask
  (custom-migrations.util/with-temp-schedule! [scheduler]
    (qs/delete-trigger scheduler (triggers/key "metabase.task.truncate-audit-log.trigger"))
    (qs/delete-job scheduler (jobs/key "metabase.task.truncate-audit-log.job"))))

(define-migration DeleteSendPulsesTask
  (custom-migrations.util/with-temp-schedule! [scheduler]
    (qs/delete-trigger scheduler (triggers/key "metabase.task.send-pulses.trigger"))
    (qs/delete-job scheduler (jobs/key "metabase.task.send-pulses.job"))))

;; If someone upgraded to 50, then downgrade to 49, the send-pulse triggers will run into an error state due to
;; jobclass not found. And when they migrate up to 50 again, these triggers will not be triggered because it's in
;; an error state. See https://www.quartz-scheduler.org/api/1.8.6/org/quartz/Trigger.html#STATE_ERROR
;; So we need to delete this on migrate down, so when they migrate up, the triggers will be recreated.
(define-reversible-migration DeleteSendPulseTaskOnDowngrade
  (log/info "No forward migration for DeleteSendPulseTaskOnDowngrade")
  (custom-migrations.util/with-temp-schedule! [scheduler]
    (qs/delete-job scheduler (jobs/key "metabase.task.send-pulses.send-pulse.job"))))

;; The InitSendPulseTriggers is a migration in disguise, it runs once per instance
;; To make sure when someone migrate up -> migrate down -> migrate up again, this job is re-run
;; on the second migrate up.
(define-reversible-migration DeleteInitSendPulseTriggersOnDowngrade
  (log/info "No forward migration for DeleteInitSendPulseTriggersOnDowngrade")
  (custom-migrations.util/with-temp-schedule! [scheduler]
    (qs/delete-job scheduler (jobs/key "metabase.task.send-pulses.init-send-pulse-triggers.job"))))

;; No-op. The SQLite <-> H2 sample database engine swap is handled in place at startup
;; (metabase.sample-data.impl). Kept because a shipped v63 build ran a delete-based rollback here.
(define-reversible-migration MigrateAwayFromSqliteSampleDatabaseOnDowngrade nil nil)

;; when card display is area or bar,
;; 1. set the display key to :stackable.stack_display value OR leave it the same
;; 2. when series settings exist, remove the display key from each map in the series_settings list

(defn- area-bar-stacked-viz-migration
  [{display :display viz :visualization_settings :as card}]
  (if (and (#{:area :bar "area" "bar"} display)
           (:stackable.stack_type viz))
    (let [actual-display (or (:stackable.stack_display viz) display)
          new-viz        (m/update-existing viz :series_settings update-vals (fn [m] (dissoc m :display)))]
      (assoc card
             :display actual-display
             :visualization_settings new-viz))
    card))

(defn- combo-stacked-viz-migration
  [{display :display viz :visualization_settings :as card}]
  (if (#{:combo "combo"} display)
    (let [{series-settings :series_settings} viz
          series-displays                    (map :display (vals series-settings))
          new-display                        (if (and (every? some? series-displays)
                                                      (= 1 (count (distinct series-displays)))
                                                      (#{:area :bar "area" "bar"} (first (distinct series-displays))))
                                               (first series-displays)
                                               :combo)]
      (if (not (#{:combo "combo"} new-display))
        ;; we've effectively converted a :combo chart into :area or :bar since every series is shown the same way
        (area-bar-stacked-viz-migration (assoc card :display new-display))
        ;; Not all series are the same, so we keep it combo and remove the :stackable.stack_type
        (let [new-viz (dissoc viz :stackable.stack_type)]
          (assoc card :visualization_settings new-viz))))
    card))

(defn- stack-viz-settings-cleanup-migration
  [card]
  (update card :visualization_settings #(dissoc % :stackable.stack_display)))

(defn- update-stacked-viz-cards
  [partial-card]
  (-> partial-card
      area-bar-stacked-viz-migration
      combo-stacked-viz-migration
      stack-viz-settings-cleanup-migration))

(define-migration MigrateStackedAreaBarComboDisplaySettings
  (let [update! (fn [{:keys [id display visualization_settings] :as card}]
                  (t2/query-one {:update :report_card
                                 :set    {:visualization_settings visualization_settings
                                          :display                display}
                                 :where  [:= :id id]}))]
    (run! update! (eduction (keep (fn [{:keys [id display visualization_settings]}]
                                    (let [parsed-viz           (json/decode+kw visualization_settings)
                                          partial-card         {:display display :visualization_settings parsed-viz}
                                          updated-partial-card (update-stacked-viz-cards partial-card)]
                                      (when (not= partial-card updated-partial-card)
                                        (let [{updated-display :display
                                               updated-viz     :visualization_settings} updated-partial-card]
                                          {:id                     id
                                           :display                (name updated-display)
                                           :visualization_settings (json/encode updated-viz)})))))
                            (t2/reducible-query {:select [:id :display :visualization_settings]
                                                 :from   [:report_card]
                                                 :where  [:like :visualization_settings "%stackable%"]})))))

(define-reversible-migration MigrateMetricsToV2
  (metrics-v2/migrate-up!)
  (metrics-v2/migrate-down!))

(defn- raw-setting-value [key]
  (some-> (t2/query-one {:select [:value], :from :setting, :where [:= :key key]})
          :value
          encryption/maybe-decrypt-accepting-plaintext))

(define-reversible-migration MigrateUploadsSettings
  (do (when (some-> (raw-setting-value "uploads-enabled") parse-boolean)
        (when-let [db-id (some-> (raw-setting-value "uploads-database-id") parse-long)]
          (let [uploads-table-prefix (raw-setting-value "uploads-table-prefix")
                uploads-schema-name  (raw-setting-value "uploads-schema-name")]
            (t2/query {:update :metabase_database
                       :set    {:uploads_enabled      true
                                :uploads_table_prefix uploads-table-prefix
                                :uploads_schema_name  uploads-schema-name}
                       :where  [:= :id db-id]}))))
      (t2/query {:delete-from :setting
                 :where       [:in :key ["uploads-enabled"
                                         "uploads-database-id"
                                         "uploads-schema-name"
                                         "uploads-table-prefix"]]}))
  (when-let [db (t2/query-one {:select [:*], :from :metabase_database, :where :uploads_enabled})]
    (let [settings [{:key "uploads-database-id",  :value (encryption/maybe-encrypt (str (:id db)))}
                    {:key "uploads-enabled",      :value (encryption/maybe-encrypt "true")}
                    {:key "uploads-table-prefix", :value (encryption/maybe-encrypt (:uploads_table_prefix db))}
                    {:key "uploads-schema-name",  :value (encryption/maybe-encrypt (:uploads_schema_name db))}]]
      (->> settings
           (filter :value)
           (t2/insert! :setting)))))

(define-migration DecryptCacheSettings
  (let [decrypt! (fn [k]
                   (t2/update! :setting :key k {:value (raw-setting-value k)}))]
    (run! decrypt! ["query-caching-ttl-ratio"
                    "query-caching-min-ttl"
                    "enable-query-caching"])))

(defn- column->column-key
  "Computes a modern viz setting column key for a `column`. The modern format is [\"name\",`name`]."
  [{name "name"}]
  (when name
    (json/encode ["name" name])))

(defn- column->legacy-column-key
  "Computes a legacy viz setting column key for a `column`.
  If the `field_ref` has a field name and not a field id, or if the `field_ref` is for an aggregation column, returns a
  column key of the modern format [\"name\",`name`].
  In other cases returns a legacy column key of the format [\"ref\",`field_ref`] where `:binning` and `:temporal-unit`
  options are removed from the `field_ref`."
  [{name "name" field-ref "field_ref" :as column}]
  (let [field-ref (or field-ref (when name ["field" name nil]))
        [ref-type field-id-or-name ref-options] field-ref
        field-ref (if (and (#{"field" "expression" "aggregation"} ref-type) ref-options)
                    [ref-type field-id-or-name (not-empty (dissoc ref-options "binning" "temporal-unit"))]
                    field-ref)]
    (cond
      (or (and (= ref-type "field") (string? field-id-or-name)) (= ref-type "aggregation"))
      (column->column-key column)

      field-ref
      (json/encode ["ref" field-ref]))))

(defn- update-legacy-column-keys-in-viz-settings
  "Updates `:column_settings` keys. Unmatched keys are retained."
  [viz-settings result-metadata old-key-fn new-key-fn]
  (let [key->column (m/index-by old-key-fn result-metadata)]
    (m/update-existing viz-settings "column_settings" update-keys
                       (fn [key]
                         (if-let [column (get key->column key)]
                           (or (new-key-fn column) key)
                           key)))))

(defn- migrate-legacy-column-keys-in-viz-settings
  "Migrates legacy `:column_settings` keys that have serialized field refs to name-based column keys. Unmatched keys are
  retained."
  [viz-settings result-metadata]
  (update-legacy-column-keys-in-viz-settings viz-settings result-metadata column->legacy-column-key column->column-key))

(defn- rollback-legacy-column-keys-in-viz-settings
  "Rollbacks changes to `:column_settings` keys and brings field ref-based column keys back. Unmatched keys are
  retained."
  [viz-settings result-metadata]
  (update-legacy-column-keys-in-viz-settings viz-settings result-metadata column->column-key column->legacy-column-key))

(defn- json-column-key-like-clause
  [key column]
  [:or [:like column (str "%\\\\\"" key "\\\\\"%")]
   ;; MySQL with NO_BACKSLASH_ESCAPES disabled:
   [:like column (str "%\\\\\\\"" key "\\\\\\\"%")]])

(defn- update-legacy-column-keys-in-card-viz-settings
  "Updates `:visualization_settings` of each card that contains `:column_settings` by calling `update-viz-settings`
  function. Can be used to both migrate and rollback the viz settings changes. `:result_metadata` of each card is used
  to find the deduplicated column name by the field reference and compute the new column key."
  [column-key-tag update-viz-settings-fn]
  (let [update-one! (fn [{id :id viz-settings :visualization_settings result-metadata :result_metadata}]
                      (let [viz-settings         (json/decode viz-settings)
                            result-metadata      (json/decode result-metadata)
                            updated-viz-settings (update-viz-settings-fn viz-settings result-metadata)]
                        (when (not= viz-settings updated-viz-settings)
                          (t2/query-one {:update :report_card
                                         :set    {:visualization_settings (json/encode updated-viz-settings)}
                                         :where  [:= :id id]}))))]
    (run! update-one! (t2/reducible-query {:select [:id :visualization_settings :result_metadata]
                                           :from   [:report_card]
                                           :where  [:and [:not= :result_metadata nil]
                                                    [:like :visualization_settings "%column_settings%"]
                                                    (json-column-key-like-clause column-key-tag :visualization_settings)]}))))

(define-reversible-migration MigrateLegacyColumnKeysInCardVizSettings
  (update-legacy-column-keys-in-card-viz-settings "ref" migrate-legacy-column-keys-in-viz-settings)
  (update-legacy-column-keys-in-card-viz-settings "name" rollback-legacy-column-keys-in-viz-settings))

(defn- update-legacy-column-keys-in-dashboard-card-viz-settings
  "Updates `:visualization_settings` of each dashboard card that contains `:column_settings` by calling
  `update-viz-settings` function. Can be used to both migrate and rollback the viz settings changes. `:result_metadata`
  of each referenced card is used to find the deduplicated column name by the field reference and compute the new column
  key."
  [column-key-tag update-viz-settings-fn]
  (let [update-one! (fn [{id :id viz-settings :visualization_settings result-metadata :result_metadata}]
                      (let [viz-settings         (json/decode viz-settings)
                            result-metadata      (json/decode result-metadata)
                            updated-viz-settings (update-viz-settings-fn viz-settings result-metadata)]
                        (when (not= viz-settings updated-viz-settings)
                          (t2/query-one {:update :report_dashboardcard
                                         :set    {:visualization_settings (json/encode updated-viz-settings)}
                                         :where  [:= :id id]}))))]
    (run! update-one! (t2/reducible-query {:select [:dc.id :dc.visualization_settings :c.result_metadata]
                                           :from   [[:report_card :c]]
                                           :join   [[:report_dashboardcard :dc] [:= :dc.card_id :c.id]]
                                           :where  [:and [:not= :c.result_metadata nil]
                                                    [:like :dc.visualization_settings "%column_settings%"]
                                                    (json-column-key-like-clause column-key-tag :dc.visualization_settings)]}))))

(define-reversible-migration MigrateLegacyColumnKeysInDashboardCardVizSettings
  (update-legacy-column-keys-in-dashboard-card-viz-settings "ref" migrate-legacy-column-keys-in-viz-settings)
  (update-legacy-column-keys-in-dashboard-card-viz-settings "name" rollback-legacy-column-keys-in-viz-settings))

(defn- last-stage-number
  [outer-query]
  (loop [query (:query outer-query), i 0]
    (if-let [source-query (:source-query query)]
      (recur source-query (inc i))
      i)))

(defn- set-target-stage-number
  [mapping last-stage]
  (if-let [target (:target mapping)]
    (cond-> mapping
      (and (vector? target) (= (get target 0) "dimension"))
      (assoc-in [:target 2 :stage-number] last-stage))
    mapping))

(defn- set-parameter-stage-numbers
  [record last-stage]
  (when-let [orig-pmappings (some-> record :parameter_mappings json/decode+kw)]
    (let [pmappings (map #(set-target-stage-number % last-stage) orig-pmappings)]
      (when (not= pmappings orig-pmappings)
        pmappings))))

(defn- card->last-stage
  [record]
  (if (= (:c_type record) "model")
    ;; models are not transparent
    0
    ;; questions and metrics are
    (-> record
        :dataset_query
        json/decode+kw
        last-stage-number)))

(defn- add-stage-numbers-to-parameter-mapping-targets
  []
  (let [prev-card-last-stage (volatile! nil)]
    (run!
     (fn [record]
       (let [card-id (:c_id record)
             [prev-card-id prev-last-stage] @prev-card-last-stage
             last-stage (if (= card-id prev-card-id)
                          prev-last-stage
                          (let [ls (card->last-stage record)]
                            (vreset! prev-card-last-stage [card-id ls])
                            ls))]
         (when-let [new-mappings (set-parameter-stage-numbers record last-stage)]
           (t2/query {:update :report_dashboardcard
                      :set    {:parameter_mappings (json/encode new-mappings)}
                      :where  [:= :id (:dc_id record)]}))))
     (t2/reducible-query {:select     [[:c.id :c_id] [:c.type :c_type] :c.dataset_query
                                       [:dc.id :dc_id] :dc.parameter_mappings]
                          :from       [[:report_card :c]]
                          :inner-join [[:report_dashboardcard :dc] [:= :dc.card_id :c.id]]
                          :where      [:!= :dc.parameter_mappings "[]"]
                          :order-by   [:c.id]}))))

(defn- remove-target-stage-number
  [mapping]
  (if-let [target (:target mapping)]
    (cond-> mapping
      (and (vector? target) (= (get target 0) "dimension"))
      (update :target subvec 0 2))
    mapping))

(defn- remove-parameter-stage-numbers
  [record]
  (when-let [orig-pmappings (some-> record :parameter_mappings json/decode+kw)]
    (let [pmappings (map remove-target-stage-number orig-pmappings)]
      (when (not= pmappings orig-pmappings)
        pmappings))))

(defn- remove-stage-numbers-from-parameter-mapping-targets
  []
  (run!
   (fn [record]
     (when-let [new-mappings (remove-parameter-stage-numbers record)]
       (t2/query {:update :report_dashboardcard
                  :set    {:parameter_mappings (json/encode new-mappings)}
                  :where  [:= :id (:id record)]})))
   (t2/reducible-query {:select [:id :parameter_mappings]
                        :from   [:report_dashboardcard]
                        :where  [:!= :parameter_mappings "[]"]})))

(define-reversible-migration AddStageNumberToParameterMappingTargets
  (add-stage-numbers-to-parameter-mapping-targets)
  (remove-stage-numbers-from-parameter-mapping-targets))

(defn- dimension?
  [x]
  (and (vector? x)
       (< 1 (count x) 4)
       (= (get x 0) "dimension")))

(defn- update-parameter-mapping-target-dimension
  [parameter-mapping-entry update-fn]
  (let [parameter-mapping (val parameter-mapping-entry)
        target (:target parameter-mapping)
        dimension (:dimension target)
        new-dimension (cond-> dimension
                        (and (= (:type target) "dimension")
                             (dimension? dimension))
                        update-fn)]
    (if (not= new-dimension dimension)
      (let [new-dimension-str (json/encode new-dimension)
            new-dimension-key (keyword new-dimension-str)]
        [new-dimension-key (-> parameter-mapping
                               (assoc :id new-dimension-str)
                               (update :target assoc :id new-dimension-str :dimension new-dimension))])
      parameter-mapping-entry)))

(defn- update-column-settings-target-dimensions
  "This can update any map containing :click_behavior and is called with visualization_settings too."
  [column-settings click-behavior->update-fn]
  (let [click-behavior (:click_behavior column-settings)
        update-fn (click-behavior->update-fn click-behavior)]
    (cond-> column-settings
      (and update-fn
           (= (:linkType click-behavior) "question")
           (-> click-behavior :parameterMapping map?))
      (update-in [:click_behavior :parameterMapping]
                 (fn [mappings]
                   (into {}
                         (map #(update-parameter-mapping-target-dimension % update-fn))
                         mappings))))))

(defn- update-viz-settings-target-dimensions
  [viz-settings click-behavior->update-fn]
  (cond-> viz-settings
    (-> viz-settings :column_settings map?)
    (update :column_settings
            update-vals
            #(update-column-settings-target-dimensions % click-behavior->update-fn))))

(defn- set-viz-settings-parameter-stage-numbers
  [orig-viz-settings card-id->last-stage]
  (let [add-stage-number (fn [click-behavior]
                           (when-let [last-stage (-> click-behavior :targetId card-id->last-stage)]
                             #(assoc % 2 {:stage-number last-stage})))
        viz-settings (-> orig-viz-settings
                         (update-viz-settings-target-dimensions add-stage-number)
                         (update-column-settings-target-dimensions add-stage-number))]
    (when (not= viz-settings orig-viz-settings)
      viz-settings)))

(defn- question-target-card-ids
  [viz-settings]
  (keep (fn [viz-or-column-settings]
          (let [click-behavior (:click_behavior viz-or-column-settings)]
            (when (= (:linkType click-behavior) "question")
              (:targetId click-behavior))))
        (cons viz-settings
              (-> viz-settings :column_settings vals))))

(defn- add-stage-numbers-to-viz-settings-parameter-mapping-targets
  []
  (let [id-viz-settings                 ; based on Hosting Insights, a few hundred records are expected
        (into []
              (map (juxt :id (comp json/decode+kw :visualization_settings)))
              (t2/reducible-query {:select [:id :visualization_settings]
                                   :from   [:report_dashboardcard]
                                   :where  [:and
                                            [:like :visualization_settings "%\"click_behavior\"%"]
                                            [:like :visualization_settings "%[\"dimension\"%"]]}))

        target-card-ids                 ; this is not expected much more either
        (into #{}
              (comp (map second)
                    (mapcat question-target-card-ids))
              id-viz-settings)

        card-query-batch-size 1000
        card-id->last-stage             ; this is expected to make just a few queries (one in known cases)
        (into {}
              (comp (partition-all card-query-batch-size)
                    (mapcat #(t2/reducible-query {:select [:id :dataset_query [:type :c_type]]
                                                  :from   [:report_card]
                                                  :where  [:in :id %]}))
                    (map (juxt :id card->last-stage)))
              target-card-ids)]
    (run!
     (fn [[id viz-settings]]
       (when-let [new-viz-settings (set-viz-settings-parameter-stage-numbers viz-settings card-id->last-stage)]
         (t2/query {:update :report_dashboardcard
                    :set    {:visualization_settings (json/encode new-viz-settings)}
                    :where  [:= :id id]})))
     id-viz-settings)))

(defn- remove-viz-settings-parameter-stage-numbers
  [record]
  (let [orig-viz-settings (some-> record :visualization_settings json/decode+kw)
        remove-stage-numbers (constantly #(subvec % 0 2))
        viz-settings (-> orig-viz-settings
                         (update-viz-settings-target-dimensions remove-stage-numbers)
                         (update-column-settings-target-dimensions remove-stage-numbers))]
    (when (not= viz-settings orig-viz-settings)
      viz-settings)))

(defn- remove-stage-numbers-from-viz-settings-parameter-mapping-targets
  []
  (run!
   (fn [record]
     (when-let [new-mappings (remove-viz-settings-parameter-stage-numbers record)]
       (t2/query {:update :report_dashboardcard
                  :set    {:visualization_settings (json/encode new-mappings)}
                  :where  [:= :id (:id record)]})))
   (t2/reducible-query {:select [:id :visualization_settings]
                        :from   [:report_dashboardcard]
                        :where  [:and
                                 [:like :visualization_settings "%\"click_behavior\"%"]
                                 [:like :visualization_settings "%[\"dimension\"%"]]})))

(define-reversible-migration AddStageNumberToVizSettingsParameterMappingTargets
  (add-stage-numbers-to-viz-settings-parameter-mapping-targets)
  (remove-stage-numbers-from-viz-settings-parameter-mapping-targets))

;; Migrate alerts to notifications
;; on migrate up:
;; - migrate alerts from pulse table to notification table
;; - And then on startup new send notification triggers are created by running
;; [[metabase.notification.task.send-trigger/init-send-notification-triggers!]]
(define-migration MigrateAlertToNotification
  (pulse-to-notification/migrate-alerts!))

(define-reversible-migration MigrateClickHouseDetailsToMultiDB
  (let [update-one! (fn [{:keys [id details]}]
                      (let [stored details
                            decrypted-details (encrypted-json-out details)
                            scan-all-databases? (boolean (:scan-all-databases decrypted-details))
                            db-filters-type (if scan-all-databases? "all" "inclusion")
                            dbname (:dbname decrypted-details)
                            db-filters-patterns (if (and (string? dbname) (seq dbname))
                                                  (str/join ", " (str/split (str/trim dbname) #" +"))
                                                  "default")
                            new-details (merge decrypted-details
                                               {:enable-multiple-db true}
                                               {:db-filters-type db-filters-type}
                                               (when-not scan-all-databases?
                                                 {:db-filters-patterns db-filters-patterns}))
                            encrypted-details (encrypted-json-in stored new-details)]
                        (t2/query {:update :metabase_database
                                   :set    {:details encrypted-details}
                                   :where  [:= :id id]})))]
    (run! update-one! (t2/reducible-query {:select [:id :details]
                                           :from   [:metabase_database]
                                           :where  [:= :engine "clickhouse"]})))
  (let [rollback-one! (fn [{:keys [id details]}]
                        (let [stored details
                              decrypted-details (encrypted-json-out details)
                              new-details (dissoc decrypted-details
                                                  :enable-multiple-db
                                                  :db-filters-type
                                                  :db-filters-patterns)
                              encrypted-details (encrypted-json-in stored new-details)]
                          (t2/query {:update :metabase_database
                                     :set    {:details encrypted-details}
                                     :where  [:= :id id]})))]
    (run! rollback-one! (t2/reducible-query {:select [:id :details]
                                             :from   [:metabase_database]
                                             :where  [:= :engine "clickhouse"]}))))

;; This migration is purely to avoid breaking stats/dev instances that have existing transforms without a `type` field.
;; This was commented out before the 57 release since this was a migration purely to avoid any breakages internally.
(define-migration BackfillTransformSourceType
  ;; Copied logic from metabase-enterprise.transforms.models.transform, aside from query normalization
  #_(let [parse-transform-source (fn [source-json]
                                   (-> source-json
                                       (json-out true)
                                       (m/update-existing :type keyword)))
          ;; Copied from metabase.lib.schema/native-only-query?
          native-only-query?     (fn [query]
                                   (and (map? query)
                                        (= (count (:stages query)) 1)
                                        (= (get-in query [:stages 0 :lib/type]) "mbql.stage/native")))
          transforms             (t2/query {:select [:id :source]
                                            :from   [:transform]})]
      (doseq [{:keys [id source]} transforms]
        (let [parsed-source  (parse-transform-source source)
              source-type    (:type parsed-source)
              query          (:query parsed-source)
              transform-type (case source-type
                               :python "python"
                               :query  (if (native-only-query? query) "native" "mbql")
                               (throw (ex-info (str "Unable to categorize transform with unknown source type: " source-type)
                                               {:transform-id id :source-type source-type})))]
          (t2/update! :transform id {:source_type transform-type})))))

(define-migration BackfillTransformTargetDbId
  ;; Backfills the target_db_id column for existing transform records.
  ;;
  ;; For query transforms, uses source.query.database as the source of truth.
  ;; For python transforms, uses target.database. Records with no database
  ;; information are left with nil target_db_id.
  ;;
  ;; Skips transforms whose referenced database no longer exists (leaves target_db_id NULL),
  ;; since the subsequent FK constraint migration would fail if stale DB references were set.
  (let [existing-db-ids (into #{} (map :id) (t2/query {:select [:id] :from [:metabase_database]}))]
    (doseq [{:keys [id source target]} (t2/query {:select [:id :source :target]
                                                  :from   [:transform]
                                                  :where  [:= :target_db_id nil]})]
      (let [source-map (json-out source false)
            target-map (json-out target false)
            ;; Mirror the app-code logic: for query transforms, source.query.database is the source of truth;
            ;; for python transforms, target.database is the only option.
            db-id      (or (get-in source-map ["query" "database"])
                           (get target-map "database"))]
        (when (and db-id (existing-db-ids db-id))
          (t2/update! :transform id {:target_db_id db-id}))))))

(define-migration SetTransformSourceDatabaseId
  (doseq [transform (t2/select [:transform :id :source])]
    (let [parsed-source (-> transform :source json/decode+kw)
          db-id       (case (keyword (:type parsed-source))
                        :query (get-in parsed-source [:query :database])
                        :python (parsed-source :source-database)
                        nil)]
      (t2/update! :transform (:id transform) {:source_database_id db-id}))))

(define-migration MoveExistingAtSymbolUserAttributes
  (reserve-at-symbol-user-attributes/migrate!))

(define-reversible-migration UnifySourceTablesFormat
  (let [tables [{:table :transform           :pks [:id]                  :where [:= :source_type "python"]}
                {:table :workspace_transform :pks [:workspace_id :ref_id]}]
        python? (fn [source]
                  (= "python" (get (json-out source false) "type")))
        all-rows (into []
                       (mapcat (fn [{:keys [table pks] w :where}]
                                 (->> (t2/query (cond-> {:select (into [:source] pks)
                                                         :from   [table]}
                                                  w (assoc :where w)))
                                      (filter #(or w (python? (:source %))))
                                      (map #(assoc % ::table table ::pks pks)))))
                       tables)
        all-ids  (into #{}
                       (mapcat (fn [{:keys [source]}]
                                 (let [st (get (json-out source false) "source-tables")]
                                   (when (map? st)
                                     (filter int? (vals st))))))
                       all-rows)
        metadata (when (seq all-ids)
                   (into {}
                         (map (fn [{:keys [id db_id schema name]}]
                                [id {"database_id" db_id "schema" schema "table" name}]))
                         (t2/query {:select [:id :db_id :schema :name]
                                    :from   [:metabase_table]
                                    :where  [:in :id all-ids]})))]
    (doseq [{:keys [source] :as row} all-rows]
      (let [parsed (json-out source false)
            st     (get parsed "source-tables")]
        (when (map? st)
          (let [entries (mapv (fn [[alias v]]
                                (if (int? v)
                                  ;; Integer value: backfill all metadata (database_id, schema, table) from DB.
                                  (merge {"alias" alias "table_id" v}
                                         (get metadata v))
                                  ;; Ref-map value: already has database_id/schema/table; table_id is
                                  ;; resolved lazily by normalize-source-tables when the transform is saved via the API.
                                  (assoc v "alias" alias)))
                              st)
                pks     (::pks row)]
            (t2/query {:update (::table row)
                       :set    {:source (json-in (assoc parsed "source-tables" entries))}
                       :where  (into [:and] (map #(vector := % (get row %)) pks))}))))))
  (let [convert-back
        (fn [source-json]
          (let [parsed (json-out source-json false)]
            (when-let [st (get parsed "source-tables")]
              (when (sequential? st)
                (let [m (into {} (map (fn [entry]
                                        [(get entry "alias")
                                         (or (get entry "table_id") entry)]))
                              st)]
                  (json-in (assoc parsed "source-tables" m)))))))
        tables  [{:table :transform           :pks [:id]                  :where [:= :source_type "python"]}
                 {:table :workspace_transform :pks [:workspace_id :ref_id]}]
        python? (fn [source]
                  (= "python" (get (json-out source false) "type")))]
    (doseq [{:keys [table pks] w :where} tables]
      (doseq [row (cond->> (t2/query (cond-> {:select (into [:source] pks)
                                              :from   [table]}
                                       w (assoc :where w)))
                    (not w) (filter #(python? (:source %))))]
        (when-let [new-source (convert-back (:source row))]
          (t2/query {:update table
                     :set    {:source new-source}
                     :where  (into [:and] (map #(vector := % (get row %)) pks))}))))))
(define-migration FixClickHouseUploadDBSchemaNames
  "This data migration is meant to fix the issues seen in #69667, #68298 and #65945.
   We made the driver feature `schemas` conditional on the `enable-multiple-db` DB connection setting.
   So for DBs with `enable-multiple-db` set to false (such as our cloud hosted upload DBs), the `schemas` feature was
   false. This meant that when a user disabled uploads, or changed their upload DBs, and then re-enabled uploads or
   changed their upload DB back, the `uploads_schema_name` field of the DB was set to null. So any uploads made after
   the `uploads_schema_name` field was set to null were created as tables with a null `schema`. For example:
   ;; metabase_database
   | id | engine     | name      | uploads_enabled | uploads_schema_name |
   | 2  | clickhouse | upload_db | true            | null                | ;; `uploads_schema_name` set to null after disabling and re-enabling uploads
   ;; metabase_table
   | id | db_id | name | schema | active | is_upload |
   | 1  | 2     | t1   | db_foo | true   | true      | ;; created before uploads_schema_name was set to null
   | 2  | 2     | t2   | null   | true   | true      | ;; created after uploads_schema_name was set to null
   On the clickhouse DB these tables are still created in a schema, particularly the one specified in the `dbname`
   field of the DB `details`. This meant that the next time the DB sync ran, it would find this table under that
   schema, and would not find that table with a null schema. So then it would create a new table with the same name
   and a schema, and mark the old table with the null schema as inactive. For example:
   ;; metabase_table
   | id | db_id | name | schema | active | is_upload |
   | 1  | 2     | t1   | db_foo | true   | true      | ;; this table has a schema so it's synced correctly
   | 2  | 2     | t2   | null   | false  | true      | ;; this table is now inactive since it has a null schema and isn't found by sync
   | 3  | 2     | t2   | db_foo | true   | false     | ;; this is the new table created by sync with the same name and a schema
   We create models based on upload tables, and since the upload tables got marked as inactive, attempting to access
   these models would give an inactive table error."
  ;; Look for a clickhouse DB with uploads_enabled
  (let [clickhouse-upload-db (t2/query {:select [:id :details :uploads_schema_name]
                                        :from [:metabase_database]
                                        :where [:and
                                                [:= :engine "clickhouse"]
                                                [:= :uploads_enabled true]]})
        ;; If this DB has a null `uploads_schema_name`, then set the `uploads_schema_name` to the value of the `dbname`
        set-uploads-schema-name! (fn [{:keys [id details uploads_schema_name]}]
                                   (let [decrypted-details (encrypted-json-out details)
                                         db-name (:dbname decrypted-details)]
                                     (when (and db-name (not uploads_schema_name))
                                       (t2/query {:update :metabase_database
                                                  :set    {:uploads_schema_name db-name}
                                                  :where  [:= :id id]}))))]
    (if (< 1 (count clickhouse-upload-db))
      (log/warn "FixClickHouseUploadDBSchemaNames: expected at most 1 ClickHouse upload database, found" (count clickhouse-upload-db))
      (do
        (run! set-uploads-schema-name! clickhouse-upload-db)
        ;; Look for any inactive upload tables with a null schema
        (let [inactive-upload-tables (t2/query {:select [:mt.id :mt.name :mt.db_id :md.uploads_schema_name]
                                                :from [[:metabase_table :mt]]
                                                :join [[:metabase_database :md] [:= :mt.db_id :md.id]]
                                                :where [:and
                                                        [:= :md.engine "clickhouse"]
                                                        [:= :md.uploads_enabled true]
                                                        [:not= :md.uploads_schema_name nil]
                                                        [:= :mt.schema nil]
                                                        [:= :mt.active false]
                                                        [:= :mt.is_upload true]]})
              retire-and-revive-upload-table! (fn [{:keys [id name db_id uploads_schema_name]}]
                                                ;; Look for an active non-upload table with the same name and the correct `uploads_schema_name`
                                                ;; Set it to be inactive and rename it to satisfy the (db_id, name, schema) unique key
                                                (t2/query {:update :metabase_table
                                                           :set {:active false
                                                                 :name (str name "_retired_69667")}
                                                           :where [:and
                                                                   [:= :name name]
                                                                   [:= :schema uploads_schema_name]
                                                                   [:= :active true]
                                                                   [:= :is_upload false]
                                                                   [:= :db_id db_id]]})
                                                ;; Set the inactive upload table to be active and set the schema to the correct `uploads_schema_name`
                                                (t2/query {:update :metabase_table
                                                           :set {:active true
                                                                 :schema uploads_schema_name}
                                                           :where [:= :id id]}))]
          (run! retire-and-revive-upload-table! inactive-upload-tables))))))

(defn- legacy-checkpoint-column-name
  "Extract the column name from a legacy column-unique-key string.
   Uses the same format as [[metabase.lib.metadata.column/unpack-unique-key]]:
   `column-unique-key-v<version>$<column-key>`."
  [unique-key]
  (when-let [[_match _version column-key] (re-find #"^column-unique-key-v(\d+)\$(.+$)" unique-key)]
    column-key))

(defn- legacy-checkpoint-source-table-id
  "Extract the source table ID from a parsed transform source for checkpoint migration.
   Returns nil for native transforms (which can't be migrated)."
  [parsed]
  (case (keyword (:type parsed))
    :query  (get-in parsed [:query :stages 0 :source-table])
    :python (let [source-tables (:source-tables parsed)]
              (cond
                ;; vec format: [{:alias "t" :table_id 42}]
                (sequential? source-tables)
                (when (= 1 (count source-tables))
                  (:table_id (first source-tables)))
                ;; map format: {"t" 42} or {"t" {:table_id 42}}
                (map? source-tables)
                (when (= 1 (count source-tables))
                  (let [v (first (vals source-tables))]
                    (if (map? v) (:table_id v) v)))))
    nil))

(defn- resolve-checkpoint-field-id
  "Try to resolve a legacy checkpoint-filter-unique-key to a field ID."
  [parsed]
  (when-let [unique-key (get-in parsed [:source-incremental-strategy :checkpoint-filter-unique-key])]
    (when-let [column-name (legacy-checkpoint-column-name unique-key)]
      (when-let [table-id (legacy-checkpoint-source-table-id parsed)]
        (when (int? table-id)
          (t2/select-one-pk :model/Field
                            :table_id table-id
                            :name column-name
                            :active true))))))

(define-migration RemoveLegacyIncrementalStrategies
  (doseq [{:keys [id source]} (t2/select [:transform :id :source])]
    (let [parsed (json-out source true)]
      (when (:source-incremental-strategy parsed)
        (if-let [field-id (resolve-checkpoint-field-id parsed)]
          ;; Migrate: replace legacy keys with checkpoint-filter-field-id
          (let [migrated (update parsed :source-incremental-strategy
                                 (fn [s]
                                   (-> s
                                       (dissoc :checkpoint-filter-unique-key :checkpoint-filter)
                                       (assoc :checkpoint-filter-field-id field-id))))]
            (t2/query {:update :transform
                       :set    {:source (json-in migrated)}
                       :where  [:= :id id]}))
          ;; Can't migrate: strip incremental strategy
          (t2/query {:update :transform
                     :set    {:source (json-in (dissoc parsed :source-incremental-strategy))}
                     :where  [:= :id id]}))))))

(defn- batched-data-layer-update!
  "Update `metabase_table.data_layer` in 500K ID-range chunks to avoid timeout on large instances.
   Computes min/max ID once and strides through the range. A final unbounded UPDATE catches any
   rows inserted during the migration."
  [from-values case-expr]
  (let [batch-size 500000
        {:keys [min-id max-id]} (t2/query-one
                                 {:select [[[:min :id] :min-id]
                                           [[:max :id] :max-id]]
                                  :from   [:metabase_table]})]
    (when (and min-id max-id)
      (loop [start (long min-id)]
        (when (<= start (long max-id))
          (t2.execute/query-one
           {:update :metabase_table
            :set    {:data_layer case-expr}
            :where  [:and
                     [:>= :id start]
                     [:< :id (+ start batch-size)]
                     [:not-in :data_layer from-values]]})
          (recur (+ start batch-size))))
      ;; catch any rows inserted above the original max-id during the migration
      (t2.execute/query-one
       {:update :metabase_table
        :set    {:data_layer case-expr}
        :where  [:and
                 [:> :id max-id]
                 [:not-in :data_layer from-values]]}))))

;; Intentionally not using define-reversible-migration here to avoid wrapping in a transaction.
;; A single long transaction on millions of rows can hit connection/transaction timeouts.
;; Each batch runs as its own implicit transaction instead.
;; Partial completion is safe: :model/Table's transform-data-layer handles on-read conversion
;; of any unconverted rows in both directions (58<->59).
(defrecord DropMedallionNamesForDataLayer []
  CustomTaskChange
  (execute [_ _database]
    (batched-data-layer-update!
     ["hidden" "internal" "final"]
     [:case [:= :data_layer "copper"] "hidden" :else "final"]))
  (getConfirmationMessage [_]
    "Custom migration: DropMedallionNamesForDataLayer")
  (setUp [_])
  (validate [_ _database]
    (ValidationErrors.))
  (setFileOpener [_ _resourceAccessor])

  CustomTaskRollback
  (rollback [_ _database]
    (when (should-execute-change?)
      (batched-data-layer-update!
       ["copper" "bronze" "silver" "gold"]
       [:case [:= :data_layer "hidden"] "copper" :else "bronze"]))))

(defn- find-table-id
  "Find a metabase_table by db-id, schema, and name using case-insensitive matching,
   preferring an exact case match when one exists."
  [db-id schema table-name]
  (:id (first (t2/query {:select   [:id]
                         :from     [:metabase_table]
                         :where    [:and
                                    [:= :db_id db-id]
                                    (if (some? schema)
                                      [:= [:lower :schema] [:lower schema]]
                                      [:is :schema nil])
                                    [:= [:lower :name] [:lower table-name]]]
                         :order-by [[[:case
                                      [:and
                                       [:= :name table-name]
                                       (if (some? schema)
                                         [:= :schema schema]
                                         [:is :schema nil])]
                                      0
                                      :else 1]
                                     :asc]]
                         :limit    1}))))

(define-migration BackfillTransformTargetTables
  ;; For each transform that has a target (database, schema, name), ensure a metabase_table row exists.
  ;; If the table already exists (active or inactive), do nothing. Otherwise, insert a transform target row.
  (let [;; Reproduces humanization/name->human-readable-name :simple (can't call library code in migrations)
        acronyms  #{"id" "url" "ip" "uid" "uuid" "guid"}
        cap-word  (fn [word]
                    (let [lower (lower-case-en word)]
                      (if (contains? acronyms lower)
                        (upper-case-en word)
                        (if (= word (upper-case-en word))
                          (str/capitalize word)
                          (str (str/capitalize (subs word 0 1)) (subs word 1))))))
        humanize  (fn [s]
                    (when (seq s)
                      (let [result (str/join " " (for [part  (str/split s #"[-_\s]+")
                                                       :when (not (str/blank? part))]
                                                   (cap-word part)))]
                        (if (str/blank? result) s result))))
        upsert-table! (fn [db-id schema table-name]
                        (or (find-table-id db-id schema table-name)
                            (try
                              (t2/query {:insert-into :metabase_table
                                         :values      [{:db_id               db-id
                                                        :schema              schema
                                                        :name                table-name
                                                        :display_name        (humanize table-name)
                                                        :active              false
                                                        :transform_target    true
                                                        :data_source         "metabase-transform"
                                                        :data_authority      "computed"
                                                        :initial_sync_status "complete"
                                                        :created_at          [:now]
                                                        :updated_at          [:now]}]})
                              (find-table-id db-id schema table-name)
                              (catch Exception _
                                (find-table-id db-id schema table-name)))))]
    ;; Create provisional tables for transform targets that don't exist yet
    (run! (fn [{:keys [target target_db_id]}]
            (let [target-map (json-out target false)]
              (when-let [table-name (get target-map "name")]
                (let [schema (get target-map "schema")
                      db-id  target_db_id]
                  (upsert-table! db-id schema table-name)))))
          (t2/reducible-query {:select [:target :target_db_id]
                               :from   [:transform]
                               :where  [:not= :target_db_id nil]}))))

(define-migration BackfillTransformTargetTableId
  ;; For each transform with a non-null target_db_id, extract the table_id from the target JSON column.
  ;; If table_id is present in the JSON, use it directly.
  ;; If table_id is missing but name is present, look up the table by (db_id, schema, name).
  (run! (fn [{:keys [id target target_db_id]}]
          (let [target-map (json-out target false)
                table-id   (or (get target-map "table_id")
                               (when-let [table-name (get target-map "name")]
                                 (find-table-id target_db_id (get target-map "schema") table-name)))]
            (when table-id
              (t2/query {:update :transform
                         :set    {:target_table_id table-id}
                         :where  [:= :id id]}))))
        (t2/reducible-query {:select [:id :target :target_db_id]
                             :from   [:transform]
                             :where  [:and
                                      [:not= :target_db_id nil]
                                      [:= :target_table_id nil]]})))

(define-migration BackfillMetabotConversationEmbeddingHostname
  ;; Carry over the hostname portion of metabot_conversation.embed_url into the
  ;; new embedding_hostname column. Only the hostname is migrated — the path
  ;; portion of pre-flag embed_url values has no consent basis under
  ;; analytics-pii-retention-enabled and is intentionally discarded.
  (run! (fn [{:keys [id embed_url]}]
          (let [^java.net.URI parsed (try (java.net.URI. ^String embed_url) (catch Exception _ nil))
                host                 (some-> parsed .getHost not-empty)
                host*                (when host (subs host 0 (min (count host) 512)))]
            (when host*
              (t2/query {:update :metabot_conversation
                         :set    {:embedding_hostname host*}
                         :where  [:= :id id]}))))
        (t2/reducible-query {:select [:id :embed_url]
                             :from   [:metabot_conversation]
                             :where  [:and
                                      [:not= :embed_url nil]
                                      [:= :embedding_hostname nil]]})))

(define-migration BackfillMfaConfirmedAt
  ;; MFA enrollment confirmation used to live only inside the credentials JSON — encrypted at
  ;; rest when MB_ENCRYPTION_SECRET_KEY is set, and therefore invisible to SQL. Lift it into the
  ;; new auth_identity.confirmed_at column so enrollment state is queryable (admin visibility of
  ;; users without 2FA; Phase 2 mfa-required). The JSON keeps working as the source for rows
  ;; written by older code; new code writes only the column.
  (run! (fn [{:keys [id credentials]}]
          (let [creds        (encrypted-json-out credentials)
                confirmed-at (when (map? creds)
                               (try
                                 (some-> ^String (:confirmed_at creds) java.time.OffsetDateTime/parse)
                                 (catch Exception _ nil)))]
            (when confirmed-at
              (t2/query {:update :auth_identity
                         :set    {:confirmed_at confirmed-at}
                         :where  [:= :id id]}))))
        (t2/reducible-query {:select [:id :credentials]
                             :from   [:auth_identity]
                             :where  [:and
                                      [:= :provider "totp"]
                                      [:= :confirmed_at nil]]})))

(define-reversible-migration MigrateLlmProviderSettings
  (llm-providers/migrate-up!)
  (llm-providers/migrate-down!))

(define-migration BackfillExampleDashboardIdValueWithAad
  ;; `CreateSampleContentV2` runs before `setting.value_with_aad` exists, so it writes the setting's legacy `value` only.
  ;; Integer settings are `:encryption :no`, and versions before 0.58 wrote this row as the plaintext dashboard ID even
  ;; with a key set, so a numeric `value` is taken as-is; anything else must be the encrypted form newer versions write.
  (when-let [value (:value (t2/query-one {:select [:value]
                                          :from   [:setting]
                                          :where  [:and [:= :key "example-dashboard-id"] [:= :value_with_aad nil]]}))]
    (let [plain (if (re-matches #"\d+" value)
                  value
                  (encryption/maybe-decrypt value))]
      (t2/query {:update :setting
                 :set    {:value_with_aad (encryption/maybe-encrypt plain {:aad (mdb.setting/setting-aad "example-dashboard-id")})}
                 :where  [:= :key "example-dashboard-id"]}))))

;;; MCP v1 retirement: `/api/metabase-mcp` serves the v2 tool surface, which gates every tool on one of six
;;; coarse scopes. Clients connected to v0.60–v0.63 hold OAuth tokens carrying the per-entity agent scopes
;;; instead, and no legacy scope satisfies any v2 scope. The MCP endpoint refuses a token with no v2 scope
;;; with a 401 `invalid_token`, so the client re-authorizes; that re-authorization only validates if the
;;; client's registered scope snapshot includes the v2 scopes.
;;;
;;; The scope strings are literals rather than a read of `metabase.mcp.scope/v2-surface-scopes`: a
;;; migration's behaviour must be frozen against later edits to that vector.

(def ^:private ^:no-doc mcp-v2-scopes
  ["agent:content:read"
   "agent:content:write"
   "agent:query:run"
   "agent:sql:run"
   "agent:delivery:write"
   "agent:resource:read"])

(defn- json-array-out
  "Parse a JSON-array column into a vector, tolerating a row that is already a collection. Returns nil
   for anything that isn't an array — including unparseable JSON — so a malformed row is skipped
   rather than rewritten."
  [v]
  (let [parsed (cond
                 (string? v) (try (json/decode v) (catch Exception _ nil))
                 (coll? v)   v)]
    (when (sequential? parsed)
      (vec parsed))))

(define-migration WidenDynamicOAuthClientScopesForMcpV2
  ;; Raise the ceiling. Dynamically registered clients snapshot the scope set that
  ;; existed when they registered, and `validate-scope` rejects any requested scope absent from that
  ;; snapshot. Without this a user who re-authorizes is answered `400 invalid_request`, rendered raw
  ;; in the browser tab, because `/oauth/authorize` validates before narrowing. Widening the snapshot
  ;; grants nothing on its own: consent still happens per-authorization.
  (run! (fn [{:keys [id scopes]}]
          (when-let [existing (json-array-out scopes)]
            (let [widened (into existing (remove (set existing)) mcp-v2-scopes)]
              (when-not (= widened existing)
                (t2/query {:update :oauth_client
                           :set    {:scopes (json/encode widened)}
                           :where  [:= :id id]})))))
        (t2/reducible-query {:select [:id :scopes]
                             :from   [:oauth_client]
                             :where  [:= :registration_type "dynamic"]})))

(define-migration RevokeLegacyMcpOAuthTokens
  ;; Kept as a no-op. The MCP endpoint refuses legacy-scoped tokens with a 401 `invalid_token`, so the
  ;; client re-authorizes and revoking the tokens adds nothing. The changeset stays so that instances
  ;; which already ran it can still roll back past it.
  nil)

(define-migration MoveDataAppResourceCollectionsToTheirNamespace
  ;; Every data app owns a resource collection, a root collection of the `data-apps` namespace, from its insert
  ;; on (see `metabase-enterprise.data-apps.models.data-app`). Collections created before the namespace existed sit
  ;; in the default namespace; an app whose collection was deleted has none. Both are brought to the invariant here.
  (t2/query {:update :collection
             :set    {:namespace "data-apps"}
             :where  [:exists ^:allow-subquery {:select [1]
                                                :from   [:data_app]
                                                :where  [:= :data_app.resource_collection_id :collection.id]}]})
  (run! (fn [{:keys [id name]}]
          (let [collection-name (str "Data App: " name)
                ;; slugified as the Collection model does (`collection-slug-max-length`), so a later rename changes nothing
                collection-id   (t2/insert-returning-pk! :collection {:name       collection-name
                                                                      :slug       (u/slugify collection-name {:max-length 510})
                                                                      :location   "/"
                                                                      :namespace  "data-apps"
                                                                      :entity_id  (u/generate-nano-id)
                                                                      :created_at [:now]})]
            (t2/query {:update :data_app
                       :set    {:resource_collection_id collection-id}
                       :where  [:= :id id]})))
        (t2/reducible-query {:select [:id :name]
                             :from   [:data_app]
                             :where  [:= :resource_collection_id nil]})))

(define-migration DeleteDataAppDrafts
  ;; A draft reserved a data app's slug and resources before the app existed, for the SDK's query sync, which is
  ;; gone. A draft has no bundle and can never be served, so the row goes, with the permission group made for it,
  ;; as deleting an app deletes both. Its collection goes too when nothing was put in it; one that holds content
  ;; stays for an admin to look at.
  (doseq [{:keys [id resource_collection_id permission_group_id]} (t2/select :data_app :draft true)]
    (t2/query {:delete-from :data_app :where [:= :id id]})
    (when permission_group_id
      (t2/query {:delete-from :permissions_group :where [:= :id permission_group_id]}))
    (when resource_collection_id
      (let [in-collection (fn [table] (t2/exists? table :collection_id resource_collection_id))
            location      (str "/" resource_collection_id "/")]
        (when-not (or (some in-collection [:report_card :action :report_dashboard :document :timeline :pulse
                                           :native_query_snippet :metabase_table :transform])
                      (t2/exists? :collection :location [:like (str location "%")]))
          (t2/query {:delete-from :permissions :where [:= :collection_id resource_collection_id]})
          (t2/query {:delete-from :collection :where [:= :id resource_collection_id]}))))))

(defn- segment-definition-fragment
  "The decoded `definition` of a segment when it is a bare MBQL 4 fragment, such as `{\"filter\" [...]}`, and nil when
  it is empty or a full query already."
  [definition]
  (let [parsed (try (json/decode definition) (catch Exception _ nil))]
    (when (and (map? parsed)
               (seq parsed)
               (not-any? #(contains? parsed %) ["lib/type" "type" "database"]))
      parsed)))

(define-migration UpgradeSegmentDefinitionFragments
  (run! (fn [{:keys [id definition table_id db_id]}]
          (when-let [fragment (segment-definition-fragment definition)]
            (t2/query {:update :segment
                       :set    {:definition (json/encode {"database" db_id
                                                          "type"     "query"
                                                          "query"    (merge {"source-table" table_id}
                                                                            (dissoc fragment "aggregation"))})}
                       :where  [:= :id id]})))
        (t2/reducible-query {:select [:segment.id :segment.definition :segment.table_id :metabase_table.db_id]
                             :from   [:segment]
                             :join   [:metabase_table [:= :metabase_table.id :segment.table_id]]})))

(defn- unused-tag-name
  "The first of `name` followed by \" (2)\", \" (3)\", ... that no transform tag has, cut to fit the column."
  [name]
  (let [max-length 254]
    (->> (iterate inc 2)
         (map (fn [n]
                (let [suffix (str " (" n ")")]
                  (str (subs name 0 (min (count name) (- max-length (count suffix)))) suffix))))
         (remove #(t2/exists? :transform_tag :name %))
         first)))

(define-migration RenameDuplicateTransformTags
  (doseq [{tag-name :name} (t2/query {:select   [:name]
                                      :from     [:transform_tag]
                                      :group-by [:name]
                                      :having   [:> [:count :*] 1]})
          id               (rest (t2/select-pks-vec :transform_tag :name tag-name {:order-by [[:id :asc]]}))]
    (t2/query {:update :transform_tag
               :set    {:name (unused-tag-name tag-name)}
               :where  [:= :id id]})))

(define-migration RenumberDuplicateDashboardCardSeriesPositions
  (doseq [dashcard-id (into #{}
                            (map :dashboardcard_id)
                            (t2/query {:select   [:dashboardcard_id]
                                       :from     [:dashboardcard_series]
                                       :group-by [:dashboardcard_id :position]
                                       :having   [:> [:count :*] 1]}))
          [position id] (map-indexed vector (t2/select-pks-vec :dashboardcard_series
                                                               :dashboardcard_id dashcard-id
                                                               {:order-by [[:position :asc] [:id :asc]]}))]
    (t2/query {:update :dashboardcard_series
               :set    {:position position}
               :where  [:= :id id]})))

(def ^:private remote-sync-setting-renames
  "The keys of the git integration settings before they were renamed, each mapped to its key after."
  {"remote-sync-branch"              "git-sync-branch"
   "remote-sync-token"               "git-sync-token"
   "remote-sync-url"                 "git-sync-url"
   "remote-sync-type"                "git-sync-type"
   "remote-sync-branch-read-only"    "git-sync-branch-read-only"
   "remote-sync-auto-import"         "git-sync-auto-import"
   "remote-sync-auto-import-rate"    "git-sync-auto-import-rate"
   "remote-sync-task-time-limit-ms"  "git-sync-task-time-limit-ms"
   "remote-sync-git-timeout-seconds" "git-sync-timeout-seconds"})

(defn- value-with-aad-for-key
  "`value-with-aad`, a `setting.value_with_aad` stored under the key `from-key`, in the form to store under the key
  `to-key`. With MB_ENCRYPTION_SECRET_KEY set, a value shaped like ciphertext is decrypted under the AAD of `from-key`,
  throwing when it does not decrypt, and encrypted under the AAD of `to-key`; any other value, and every value without
  MB_ENCRYPTION_SECRET_KEY, is returned unchanged."
  [value-with-aad from-key to-key]
  (if (and (encryption/default-encryption-enabled?)
           (encryption/possibly-encrypted-string? value-with-aad))
    (-> value-with-aad
        (encryption/decrypt {:aad (mdb.setting/setting-aad from-key)})
        (encryption/encrypt {:aad (mdb.setting/setting-aad to-key)}))
    value-with-aad))

(defn- rename-setting-rows!
  "Move the setting row of each key of `renames` to the key it maps to, replacing any row stored there. The legacy
  `value` moves unchanged, ciphertext or plaintext alike; `value_with_aad` is rebound with [[value-with-aad-for-key]]."
  [renames]
  (doseq [{old-key :key, value-with-aad :value_with_aad} (t2/query {:select [:key :value_with_aad]
                                                                    :from   [:setting]
                                                                    :where  [:in :key (keys renames)]})
          :let [new-key (renames old-key)]]
    (t2/query {:delete-from :setting :where [:= :key new-key]})
    (t2/query {:update :setting
               :set    {:key            new-key
                        :value_with_aad (value-with-aad-for-key value-with-aad old-key new-key)}
               :where  [:= :key old-key]})))

(define-reversible-migration RenameRemoteSyncSettingsToGitSync
  (rename-setting-rows! remote-sync-setting-renames)
  (rename-setting-rows! (set/map-invert remote-sync-setting-renames)))

(defn- verified-item-exists?
  "Whether `table` has a non-archived row whose most recent `item-type` moderation review has the status `verified`."
  [table item-type]
  (t2/exists? :moderation_review
              {:join  [[table :item] [:= :item.id :moderation_review.moderated_item_id]]
               :where [:and
                       [:= :moderation_review.most_recent true]
                       [:= :moderation_review.status "verified"]
                       [:= :moderation_review.moderated_item_type item-type]
                       [:= :item.archived false]]}))

(defn- official-content-exists?
  "Whether a non-archived Official collection exists, in any namespace, or a non-archived card or dashboard that its
  most recent moderation review verified."
  []
  (or (t2/exists? :collection :authority_level "official" :archived false)
      (verified-item-exists? :report_card "card")
      (verified-item-exists? :report_dashboard "dashboard")))

(define-migration TurnGitSyncMarkOfficialOffOverOfficialContent
  (when (and (or (t2/exists? :setting {:where [:and
                                               [:= :key "git-sync-url"]
                                               [:or [:<> :value_with_aad ""] [:<> :value ""]]]})
                 (not-empty (or (env/env :mb-git-sync-url) (env/env :mb-remote-sync-url))))
             (official-content-exists?)
             (not (t2/exists? :setting :key "git-sync-mark-official")))
    (t2/query {:insert-into :setting
               :values      [{:key            "git-sync-mark-official"
                              :value          "false"
                              :value_with_aad (cond-> "false"
                                                (encryption/default-encryption-enabled?)
                                                (encryption/encrypt {:aad (mdb.setting/setting-aad
                                                                           "git-sync-mark-official")}))}]})))

(def ^:private merged-changesets
  "The `[filename id]` of each changeset by ranquild that earlier v66 builds carry and that a later changeset now does,
  or that was a mistake."
  [["migrations/2026/20261108_drop_remote_sync_object.yaml" "idq4ap"]
   ["migrations/2026/20261112_metabase_table_published_index.yaml" "mwdy5s"]
   ["migrations/2026/20261114_user_settings_ids.yaml" "dgca56"]
   ["migrations/2026/20261114_user_settings_ids.yaml" "ll09w7"]
   ["migrations/2026/20261114_user_settings_ids.yaml" "mjumxg"]
   ["migrations/2026/20261114_user_settings_ids.yaml" "qbgtgr"]
   ["migrations/2026/20261116_dashboardcard_series_position_unique.yaml" "dcs5n7"]
   ["migrations/2026/20261116_transform_tag_name_unique.yaml" "tgx7k2"]
   ["migrations/2026/20261122_drop_table_collection_id_and_is_published.yaml" "t5r8wm"]
   ["migrations/2026/20261125_rename_personal_collection_owner_key.yaml" "ggsplp"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "a6ur36"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "a8cost"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "ach9in"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "b677rb"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "bla9id"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "c4h4j3"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "cl2aqy"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "csg1oo"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "cyxd5c"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "d953t2"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "ded0lv"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "ductgy"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "e2mizs"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "ewbgou"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "f0aujo"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "f83yod"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "fmwwew"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "g0zv3x"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "gum8dg"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "gush65"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "guw4el"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "h0n1na"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "hvaabp"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "i90d0r"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "io8fmk"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "ipzna1"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "loeplp"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "lx3kdk"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "mqnngq"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "nw1jga"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "o134qi"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "obqt4q"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "og176i"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "ogmfzd"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "ovywkv"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "r6bo24"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "reca0g"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "skeb82"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "skzbfo"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "sys4nb"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "sznjlg"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "t0y84m"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "tgq14z"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "u45zyj"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "u8tmbs"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "uhhpcf"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "uwlox7"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "w4pw2h"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "w7a8jv"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "wf9dlm"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "x6c2xa"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "xwcxsg"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "y8lxkh"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "ywg2zb"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "zk108z"]
   ["migrations/2026/20261128_remote_sync_worktrees.yaml" "zqadkk"]
   ["migrations/2026/20261129_drop_table_visibility_type.yaml" "e7g5ua"]
   ["migrations/2026/20261129_drop_table_visibility_type.yaml" "n8r4wd"]
   ["migrations/2026/20261207_worktree_field_view_single_select.yaml" "r5vf8m"]
   ["migrations/2026/20261208_remote_sync_auto_import_off_over_unsynced_content.yaml" "zecel9"]
   ["migrations/2026/20261109_sync_library_collection.yaml" "tlmp7c"]])

(defn- changelog-table-key
  "The changelog table of `database`, cased as the application database stores it."
  [^Database database]
  (let [table (.getDatabaseChangeLogTableName database)]
    (keyword (if (= :postgres (mdb.connection/db-type)) (lower-case-en table) (upper-case-en table)))))

(def ^:private merged-changeset-description
  "The `description` of the changelog rows that [[RememberMergedChangesets]] adds."
  "Done by a later changeset")

(defrecord RememberMergedChangesets []
  CustomTaskChange
  (execute [_ database]
    (let [changelog (changelog-table-key database)
          recorded  (into #{}
                          (map (juxt :filename :id))
                          (t2/query {:select [:filename :id]
                                     :from   [changelog]
                                     :where  [:= :author "ranquild"]}))]
      (doseq [[filename id] merged-changesets
              :when         (not (recorded [filename id]))]
        (t2/query {:insert-into changelog
                   :values      [{:id            id
                                  :author        "ranquild"
                                  :filename      filename
                                  :dateexecuted  [:now]
                                  :orderexecuted 0
                                  :exectype      "MARK_RAN"
                                  :description   merged-changeset-description
                                  :liquibase     "4.33.0"}]}))))
  (getConfirmationMessage [_]
    "Custom migration: RememberMergedChangesets")
  (setUp [_])
  (validate [_ _database]
    (ValidationErrors.))
  (setFileOpener [_ _resourceAccessor])

  CustomTaskRollback
  (rollback [_ _database]))

(defrecord DeployRememberedChangesets []
  CustomTaskChange
  (execute [_ database]
    (let [changelog (changelog-table-key database)
          {:keys [deployment_id orderexecuted dateexecuted]}
          (t2/query-one {:select [:deployment_id :orderexecuted :dateexecuted]
                         :from   [changelog]
                         :where  [:and [:= :id "naski0"] [:= :author "ranquild"]]})]
      (t2/query {:update changelog
                 :set    {:deployment_id deployment_id
                          :orderexecuted orderexecuted
                          :dateexecuted  dateexecuted}
                 :where  [:and
                          [:= :author "ranquild"]
                          [:= :description merged-changeset-description]
                          [:= :deployment_id nil]]})))
  (getConfirmationMessage [_]
    "Custom migration: DeployRememberedChangesets")
  (setUp [_])
  (validate [_ _database]
    (ValidationErrors.))
  (setFileOpener [_ _resourceAccessor])

  CustomTaskRollback
  (rollback [_ _database]))

(def ^:private library-collection-types
  "The `collection.type` of the Library collection, of the collections Metabase creates in it, and of every collection
  that users create in those."
  ["library" "library-data" "library-metrics" "library-dashboards"])

(def ^:private library-default-entity-ids
  "The `entity_id` of the Library collection and of the collections Metabase creates in it."
  ["librarylibrarylibrary" "librarylibrarydatadat" "librarylibrarymetrics" "librarylibrarydashbrd"])

(defn- git-sync-setting-key
  "The key that the setting row `remote-sync-key` has now: its `git-sync-*` key once the changeset that renames the
  settings has run, and `remote-sync-key` before or when the rename leaves it."
  [remote-sync-key]
  (if (t2/exists? (if (= :postgres (mdb.connection/db-type)) :databasechangelog :DATABASECHANGELOG)
                  :id "tes70v" :author "ranquild")
    (get remote-sync-setting-renames remote-sync-key remote-sync-key)
    remote-sync-key))

(defn- git-sync-setting-value
  "The value of the git integration setting `remote-sync-key` that the application database stores, read under its
  current key; nil when it stores none."
  [remote-sync-key]
  (let [setting-key (git-sync-setting-key remote-sync-key)
        {value :value, value-with-aad :value_with_aad} (t2/query-one {:select [:value :value_with_aad]
                                                                       :from   [:setting]
                                                                       :where  [:= :key setting-key]})]
    (if (str/blank? value-with-aad)
      (some-> value encryption/maybe-decrypt-accepting-plaintext)
      (encryption/maybe-decrypt-accepting-plaintext value-with-aad {:aad (mdb.setting/setting-aad setting-key)}))))

(defn- git-sync-setting-env
  "The value of the git integration setting `remote-sync-key` from an environment variable under either key."
  [remote-sync-key]
  (let [env-key #(keyword (str "mb-" %))]
    (not-empty (or (env/env (env-key (get remote-sync-setting-renames remote-sync-key remote-sync-key)))
                   (env/env (env-key remote-sync-key))))))

(defn- git-sync-url-set?
  "Whether a repository URL is set, in the application database or in an environment variable."
  []
  (boolean (or (git-sync-setting-env "remote-sync-url")
               (not (str/blank? (git-sync-setting-value "remote-sync-url"))))))

(defn- git-sync-type
  "The `remote-sync-type` that the application database stores, as a string, `read-only` when it stores none."
  []
  (or (not-empty (git-sync-setting-value "remote-sync-type"))
      "read-only"))

(defn- column-exists?
  "Whether the application database has the column `column` in the table `table`."
  [table column]
  (t2/with-connection [^Connection conn]
    (let [metadata (.getMetaData conn)]
      (boolean (some (fn [[t c]]
                       (with-open [rs (.getColumns metadata nil nil t c)]
                         (.next rs)))
                     [[table column] [(upper-case-en table) (upper-case-en column)]])))))

(defn- in-library-collection?
  "Whether `table` has a row whose `collection_id` is a collection of one of the `types`."
  [table types]
  (t2/exists? table {:join  [[:collection :library_collection]
                             [:= :library_collection.id (keyword (str (name table) ".collection_id"))]]
                     :where [:in :library_collection.type types]}))

(defn- library-synced?
  "Whether the Library collection is remote-synced, which made v65 sync the content of the Library."
  []
  (t2/exists? :collection :entity_id "librarylibrarylibrary" :is_remote_synced true))

(defn- transforms-synced?
  "Whether the v65 setting `remote-sync-transforms` is on, which made v65 sync transforms."
  []
  (= "true" (or (git-sync-setting-env "remote-sync-transforms")
                (git-sync-setting-value "remote-sync-transforms"))))

(defn- library-content?
  "Whether the application database holds content that git integration syncs with the Library."
  []
  (or (t2/exists? :collection {:where [:and
                                       [:in :type library-collection-types]
                                       [:not-in :entity_id library-default-entity-ids]]})
      (t2/exists? :collection :namespace "snippets")
      (some #(in-library-collection? % library-collection-types)
            [:report_card :report_dashboard :document :timeline])
      (in-library-collection? :metabase_table_user_settings ["library-data"])
      (and (column-exists? "metabase_table" "collection_id")
           (in-library-collection? :metabase_table ["library-data"]))
      (t2/exists? :native_query_snippet)
      (t2/exists? :action :model_id nil)
      (t2/exists? :glossary)))

(defn- transforms-content?
  "Whether the application database holds transforms content that git integration syncs, leaving out the built-in
  transform tags and the default Python library."
  []
  (or (t2/exists? :collection :namespace "transforms")
      (t2/exists? :transform)
      (t2/exists? :transform_test)
      (t2/exists? :transform_tag :built_in_type nil)
      (t2/exists? :python_library :is_default false)))

(defn- content-v65-did-not-sync?
  "Whether the application database holds Library or transforms content that v65 left out of the repository and that
  git integration now syncs."
  []
  (or (and (not (library-synced?)) (library-content?))
      (and (not (transforms-synced?)) (transforms-content?))))

(define-migration MakeGitSyncReadWriteOverUnsyncedContent
  (when (and (git-sync-url-set?)
             (= "read-only" (git-sync-type))
             (content-v65-did-not-sync?))
    (let [type-key (git-sync-setting-key "remote-sync-type")
          row      {:value          "read-write"
                    :value_with_aad (cond-> "read-write"
                                      (encryption/default-encryption-enabled?)
                                      (encryption/encrypt {:aad (mdb.setting/setting-aad type-key)}))}]
      (if (t2/exists? :setting :key type-key)
        (t2/query {:update :setting :set row :where [:= :key type-key]})
        (t2/query {:insert-into :setting :values [(assoc row :key type-key)]}))
      (t2/query {:delete-from :setting
                 :where       [:in :key ["remote-sync-auto-import" "git-sync-auto-import"]]}))))

(define-migration SyncLibraryCollections
  (t2/query {:update :collection
             :set    {:is_remote_synced true}
             :where  [:in :type library-collection-types]}))
