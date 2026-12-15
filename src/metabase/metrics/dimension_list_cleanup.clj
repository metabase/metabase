(ns metabase.metrics.dimension-list-cleanup
  "The one-time cleanup of the curated dimension lists that nobody edited: [[clean-up!]].

  A metric that stored a dimension list before curated lists existed has that list as its curated list, whether or
  not anybody edited it. The cleanup recognises a list that nobody edited by comparing it with two lists:

  - the default list, which a metric with no curated list has: the columns of its own table and of its joins;
  - the old default list, which a metric created before v64 had with nothing stored. It also holds every column that
    the metric's query can reach through a foreign key. The display name of a column of a join or behind a foreign
    key comes after the display name of the column's group, as in `User - Email`, and the dimension of the first
    breakout that has one is the default."
  (:require
   [medley.core :as m]
   [metabase.app-db.core :as mdb]
   [metabase.collections.models.collection :as collection]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib-metric.core :as lib-metric]
   [metabase.lib-metric.schema :as lib-metric.schema]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.schema.temporal-bucketing :as lib.schema.temporal-bucketing]
   [metabase.metrics.core :as metrics]
   [metabase.metrics.db :as metrics.db]
   [metabase.queries.models.card :as card]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.retry :as retry]
   [toucan2.core :as t2]))

(def ^:private compared-values
  "The values of an entry on which a stored list has to agree with a default list to match it, in the order in which
  a difference between two entries is reported."
  [:id :name :column-key :display-name :description :default-temporal-unit :default])

(mr/def ::comparable-entry
  "An entry of a dimension list with each of the [[compared-values]] spelled out. The display name is the one that a
  reader of the list sees: for a stored entry its own, or else the column's."
  [:map
   [:id                    ::lib-metric.schema/dimension-id]
   [:name                  :string]
   [:column-key            ::lib-metric.schema/column-key]
   [:display-name          [:maybe :string]]
   [:description           [:maybe :string]]
   [:default-temporal-unit [:maybe ::lib.schema.temporal-bucketing/unit]]
   [:default               :boolean]])

(mr/def ::difference
  "The first value in which a stored list differs from a default list:

  - `:missing-entries`, `:extra-entries` or `:missing-and-extra-entries` when they hold other columns, with how many
    columns the stored list lacks and how many it has beyond that default list;
  - `:order` when they hold the same entries in another order;
  - otherwise one of the [[compared-values]], with the value on each side.

  `:position` is the index of the first entry that differs."
  [:map
   [:difference [:enum :id :name :column-key :display-name :description :default-temporal-unit :default
                 :order :missing-entries :extra-entries :missing-and-extra-entries]]
   [:position   {:optional true} :int]
   [:missing    {:optional true} :int]
   [:extra      {:optional true} :int]
   [:stored     {:optional true} [:maybe [:or :string :keyword :boolean ::lib-metric.schema/column-key]]]
   [:computed   {:optional true} [:maybe [:or :string :keyword :boolean ::lib-metric.schema/column-key]]]])

(mr/def ::default-list
  "The list that a stored list is compared with."
  [:enum :default-list :old-default-list])

(mr/def ::kept-list
  "Why the cleanup keeps the list of the metric Card `:card-id`, as `:reason`:

  - `:no-fk-dimension`: the list matches the old default list and holds no dimension reached through a foreign key,
    so it differs from the default list only in values that a user can set;
  - `:fk-dimension-in-use`: the list matches the old default list, and an exploration refers to one of its dimensions
    reached through a foreign key;
  - `:not-computable`: the default lists of the metric cannot be computed. `:message` says why, and is nil when the
    failure had no message;
  - `:remote-sync-read-only`: remote sync keeps the metric read-only in the worktree of the run, whatever its list
    holds;
  - `:changed-meanwhile`: when the run reads the list again to write its batch, the metric no longer stores the list
    that the run examined;
  - otherwise the `:difference` of a `::difference` with the default list named by `:compared-with`, the one of the
    two that the list is closer to."
  [:map
   [:card-id       ::lib.schema.id/card]
   [:reason        :keyword]
   [:compared-with {:optional true} ::default-list]
   [:message       {:optional true} [:maybe :string]]])

(mr/def ::report
  "What [[clean-up!]] did, or in a dry run would do, with the metrics that store a curated list."
  [:map
   [:dry-run                 :boolean]
   [:lists                   {:description "The stored lists."} :int]
   [:default-list            {:description "Those that match the default list."} :int]
   [:old-default-list        {:description "Those that match the old default list and not the default list."}
    :int]
   [:old-default-list-in-use {:description (str "Those that match the old default list and are kept because an "
                                                "exploration refers to one of their dimensions reached through a "
                                                "foreign key.")}
    :int]
   [:cleared                 {:description "The lists set to NULL."} :int]
   [:kept                    {:description "The lists left curated."} :int]
   [:display-names-removed   {:description "The kept lists that lose a display name equal to the column's own."} :int]
   [:kept-reasons            {:description "The kept lists by the `:reason` of their `::kept-list`."}
    [:map-of :keyword :int]]
   [:kept-lists              {:description (str "A `::kept-list` for each kept list, up to `:max-kept-lists` of them "
                                                "for each remote sync worktree that the report covers.")}
    [:sequential ::kept-list]]
   [:kept-lists-omitted      {:description "The kept lists that `:kept-lists` leaves out."} :int]])

(mr/def ::options
  "The options of [[clean-up!]]."
  [:map
   [:dry-run?       {:optional true} :boolean]
   [:batch-size     {:optional true} pos-int?]
   [:max-kept-lists {:optional true} nat-int?]])

(mu/defn- comparable-entry :- ::comparable-entry
  "`curated-dimension` as a comparable entry. `display-name-otherwise` is the display name that the entry shows when
  it has none of its own, or nil."
  [{:keys [id description default-temporal-unit], entry-name :name, :as curated-dimension}
   :- ::lib-metric.schema/curated-dimension
   display-name-otherwise :- [:maybe :string]]
  {:id                    id
   :name                  entry-name
   :column-key            (lib-metric/curated-dimension-key curated-dimension)
   :display-name          (or (:display-name curated-dimension) display-name-otherwise)
   :description           description
   :default-temporal-unit default-temporal-unit
   :default               (boolean (:default curated-dimension))})

(mu/defn- default-list :- [:sequential ::comparable-entry]
  "The default dimension list of a metric, from `pairs`, the computed pairs of the columns of its own table and of
  its joins."
  [pairs :- [:sequential ::lib-metric.schema/computed-pair]]
  (mapv #(comparable-entry (lib-metric/pair->curated-dimension %) (-> % :dimension :display-name)) pairs))

(mu/defn- group-prefixed-display-name :- [:maybe :string]
  "The display name that the old default list gives the dimension of `pair`: the column's own, after the display name
  of the dimension's group when the column comes from a join or is reached through a foreign key."
  [{:keys [dimension]} :- ::lib-metric.schema/computed-pair]
  (if (= "connection" (-> dimension :group :type))
    (str (-> dimension :group :display-name) " - " (or (:display-name dimension) (:name dimension)))
    (:display-name dimension)))

(mu/defn- breakout-default :- [:maybe [:map
                                       [:dimension-id ::lib-metric.schema/dimension-id]
                                       [:unit         [:maybe ::lib.schema.temporal-bucketing/unit]]]]
  "The default dimension that the old default list takes from `query`: the dimension of the first breakout that one
  of `pairs` maps to, whatever the breakout's temporal unit and binning, with that temporal unit when a user may pick
  it for the column. Returns nil when no breakout maps to a dimension."
  [pairs :- [:sequential ::lib-metric.schema/computed-pair]
   query :- ::lib.schema/query]
  (let [target->dimension (u/index-by (comp lib-metric/field-ref->key :target :mapping) :dimension pairs)]
    (some (fn [breakout]
            ;; Only a breakout on a column can map to a dimension. One on a custom expression has no binning to
            ;; remove, and [[lib/with-binning]] throws for it.
            (when-let [dimension (when (lib/clause-of-type? breakout :field)
                                   (-> breakout
                                       (lib/with-temporal-bucket nil)
                                       (lib/with-binning nil)
                                       lib-metric/field-ref->key
                                       target->dimension))]
              (let [unit (lib/raw-temporal-bucket breakout)]
                {:dimension-id (:id dimension)
                 :unit         (when (lib-metric/valid-temporal-unit-for-type? (:effective-type dimension) unit)
                                 unit)})))
          (lib/breakouts query))))

(mu/defn- old-default-list :- [:sequential ::comparable-entry]
  "The old default dimension list of a metric, from `pairs`, the computed pairs of every column that `query`, its
  query, can reach."
  [pairs :- [:sequential ::lib-metric.schema/computed-pair]
   query :- ::lib.schema/query]
  (let [{:keys [dimension-id unit]} (breakout-default pairs query)]
    (mapv (fn [pair]
            (cond-> (comparable-entry (lib-metric/pair->curated-dimension pair) (group-prefixed-display-name pair))
              (= dimension-id (-> pair :dimension :id)) (assoc :default true, :default-temporal-unit unit)))
          pairs)))

(mu/defn- entry-set-difference :- ::difference
  "The difference between `stored` and `computed`, lists that hold other columns."
  [stored   :- [:sequential ::comparable-entry]
   computed :- [:sequential ::comparable-entry]]
  (let [stored-keys   (frequencies (map :column-key stored))
        computed-keys (frequencies (map :column-key computed))
        beyond        (fn [more fewer]
                        (reduce-kv (fn [total column-key n]
                                     (+ total (max 0 (- n (get fewer column-key 0)))))
                                   0
                                   more))
        missing       (beyond computed-keys stored-keys)
        extra         (beyond stored-keys computed-keys)]
    {:difference (cond
                   (zero? extra)   :missing-entries
                   (zero? missing) :extra-entries
                   :else           :missing-and-extra-entries)
     :missing    missing
     :extra      extra}))

(mu/defn- first-difference :- [:maybe ::difference]
  "The first value in which `stored` differs from `computed`, or nil when `stored` matches it: both hold the same
  entries in the same order, and each pair of entries agrees on every one of the [[compared-values]]."
  [stored   :- [:sequential ::comparable-entry]
   computed :- [:sequential ::comparable-entry]]
  (let [compared (fn [entry] (mapv entry compared-values))]
    (when-not (= (mapv compared stored) (mapv compared computed))
      (let [same-entries? (fn [k] (= (frequencies (map k stored)) (frequencies (map k computed))))
            ;; Entries are the same ones when they have the same ids, or else when they name the same columns: a
            ;; list stored before ids were derived from the column has the columns of a default list under other ids.
            entry-key     (m/find-first same-entries? [:id :column-key])
            position      (fn [differ?]
                            (m/find-first #(differ? (nth stored %) (nth computed %)) (range (count stored))))]
        (cond
          (nil? entry-key)
          (entry-set-difference stored computed)

          (not= (mapv entry-key stored) (mapv entry-key computed))
          {:difference :order, :position (position #(not= (entry-key %1) (entry-key %2)))}

          :else
          (let [at      (position #(not= (compared %1) (compared %2)))
                differs (m/find-first #(not= (get (nth stored at) %) (get (nth computed at) %)) compared-values)]
            {:difference differs
             :position   at
             :stored     (get (nth stored at) differs)
             :computed   (get (nth computed at) differs)}))))))

(mu/defn- closer-difference :- [:map
                                [:compared-with ::default-list]
                                [:difference    ::difference]]
  "Of the differences of one stored list with the default list and with the old default list, the one with the list
  that it is closer to: a list with the same entries is closer than one with other columns, and a list with the same
  entries in the same order is closer still. Of two lists with other columns, the closer one has fewer columns that
  the stored list lacks or has beyond it. Between equally close lists, the default list."
  [with-default     :- ::difference
   with-old-default :- ::difference]
  (let [closeness (fn [{:keys [difference missing extra]}]
                    (case difference
                      (:missing-entries :extra-entries :missing-and-extra-entries) [0 (- (+ missing extra))]
                      :order                                                        [1 0]
                      [2 0]))]
    (if (pos? (compare (closeness with-old-default) (closeness with-default)))
      {:compared-with :old-default-list, :difference with-old-default}
      {:compared-with :default-list, :difference with-default})))

(mu/defn- without-own-display-names :- ::lib-metric.schema/curated-dimensions
  "`curated-dimensions` without each display name that equals the display name of the entry's column, which
  `own-display-name` gives from a column key. Such an entry shows the same name as before, and follows the column
  from then on."
  [curated-dimensions :- ::lib-metric.schema/curated-dimensions
   own-display-name   :- [:map-of ::lib-metric.schema/column-key [:maybe :string]]]
  (mapv (fn [curated-dimension]
          (let [display-name (:display-name curated-dimension)]
            (cond-> curated-dimension
              (and (some? display-name)
                   (= display-name (own-display-name (lib-metric/curated-dimension-key curated-dimension))))
              (dissoc :display-name))))
        curated-dimensions))

(mr/def ::verdict
  "What the cleanup found out about the stored list of one metric:

  - `:matches`, the default list that the stored list matches, when it matches one;
  - `:fk-dimension-ids`, for a list that matches the old default list, the ids of its dimensions reached through a
    foreign key, which the default list does not have;
  - `:kept-list`, for a list that matches neither, or whose default lists cannot be computed, why the cleanup keeps
    it;
  - `:cleaned`, for a list that was compared with the old default list, the list without the display names that
    equal the column's own, when it has any."
  [:map
   [:card-id            ::lib.schema.id/card]
   [:curated-dimensions ::lib-metric.schema/curated-dimensions]
   [:matches            {:optional true} ::default-list]
   [:fk-dimension-ids   {:optional true} [:set ::lib-metric.schema/dimension-id]]
   [:kept-list          {:optional true} ::kept-list]
   [:cleaned            {:optional true} ::lib-metric.schema/curated-dimensions]])

(mu/defn- own-display-names :- [:map-of ::lib-metric.schema/column-key [:maybe :string]]
  "The display name of the column of each of `pairs`, by column key."
  [pairs :- [:sequential ::lib-metric.schema/computed-pair]]
  (u/index-by :column-key (comp :display-name :dimension) pairs))

(mu/defn- comparable-list :- [:sequential ::comparable-entry]
  "`curated-dimensions` as comparable entries. `own-display-name` gives the display name of the column of an entry
  from its column key."
  [curated-dimensions :- ::lib-metric.schema/curated-dimensions
   own-display-name   :- [:map-of ::lib-metric.schema/column-key [:maybe :string]]]
  (mapv #(comparable-entry % (own-display-name (lib-metric/curated-dimension-key %))) curated-dimensions))

(mu/defn- old-default-list-verdict :- ::verdict
  "`verdict`, on a stored list that differs from the default list by `with-default`, with what comparing the list
  with the old default list adds. `pairs` are the computed pairs of every column that `query`, the query of the
  metric, can reach."
  [{:keys [card-id curated-dimensions], :as verdict} :- ::verdict
   with-default :- ::difference
   pairs        :- [:sequential ::lib-metric.schema/computed-pair]
   query        :- ::lib.schema/query]
  (let [display-names    (own-display-names pairs)
        with-old-default (first-difference (comparable-list curated-dimensions display-names)
                                           (old-default-list pairs query))
        cleaned          (without-own-display-names curated-dimensions display-names)]
    (cond-> (if-not with-old-default
              (assoc verdict
                     :matches          :old-default-list
                     :fk-dimension-ids (into #{} (comp (filter :fk) (map :id)) curated-dimensions))
              (let [{:keys [compared-with difference]} (closer-difference with-default with-old-default)]
                (assoc verdict :kept-list (merge {:card-id       card-id
                                                  :reason        (:difference difference)
                                                  :compared-with compared-with}
                                                 (dissoc difference :difference)))))
      (not= cleaned curated-dimensions) (assoc :cleaned cleaned))))

(mu/defn- examine :- ::verdict
  "The verdict on `curated-dimensions`, the stored list of `metric`, computed with `metadata-providerable`."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   {card-id :id, :as metric} :- ::lib.schema.metadata/metric
   curated-dimensions    :- ::lib-metric.schema/curated-dimensions]
  (let [verdict {:card-id card-id, :curated-dimensions curated-dimensions}]
    (if-let [query (lib-metric/dimensionable-query metric)]
      (let [pairs        (fn [options]
                           (lib-metric/compute-dimension-pairs metadata-providerable (:entity-id metric) query
                                                               options))
            own-pairs    (pairs {:include-implicitly-joinable? false})
            with-default (first-difference (comparable-list curated-dimensions (own-display-names own-pairs))
                                           (default-list own-pairs))]
        (if-not with-default
          (assoc verdict :matches :default-list)
          ;; Only a list that is not the default list is compared with the old default list, so only such a list
          ;; needs the columns behind every foreign key.
          (old-default-list-verdict verdict with-default (pairs nil) (lib/query metadata-providerable query))))
      (assoc verdict :kept-list {:card-id card-id, :reason :not-computable, :message "The metric has no query."}))))

(mu/defn- examine-batch :- [:sequential ::verdict]
  "The verdict on the stored list of each of the metric Cards with `card-ids`, in the order of the ids, leaving out a
  Card that stores no list. A metric whose default lists cannot be computed keeps its list."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  ;; One provider for each batch: it is dropped with the batch, so a run never holds the metadata of every table
  ;; at once.
  (let [metadata-provider (lib-metric/metadata-provider {:dimension-lists? false})
        id->metric        (m/index-by :id (lib.metadata.protocols/metadatas
                                           metadata-provider
                                           {:lib/type :metadata/metric, :id (set card-ids)}))
        ;; The examined list comes from the same read of the Card as the list that the write compares it with,
        ;; so that the two are equal unless the list changed.
        id->list          (metrics.db/curated-dimensions-by-card-id card-ids)]
    (into []
          (keep (fn [card-id]
                  (when-let [curated-dimensions (get id->list card-id)]
                    (try
                      (examine metadata-provider (get id->metric card-id) curated-dimensions)
                      (catch Throwable e
                        (log/warnf e "Keeping the dimension list of metric %d: its default lists cannot be computed"
                                   card-id)
                        {:card-id            card-id
                         :curated-dimensions curated-dimensions
                         :kept-list          {:card-id card-id, :reason :not-computable, :message (ex-message e)}})))))
          card-ids)))

(mu/defn- clears? :- :boolean
  "Whether the rules of [[clean-up!]] clear the stored list of `verdict`, for a list that the cleanup does not leave
  as it is. `dimension-id-in-use?` tells whether something outside the metric refers to the dimension with an id."
  [{:keys [matches fk-dimension-ids]} :- ::verdict
   dimension-id-in-use?               :- [:set :string]]
  (case matches
    :default-list     true
    ;; Only the dimensions reached through a foreign key show that nobody edited such a list: they have the ids that
    ;; computing the list gives them, and a dimension that a user adds gets a random id. Clearing removes them, so
    ;; the list is cleared only when none of them is in use.
    :old-default-list (boolean (and (seq fk-dimension-ids)
                                    (not-any? dimension-id-in-use? fk-dimension-ids)))
    false))

(mu/defn- in-use-dimension-ids :- [:set :string]
  "The ids of the dimensions that something outside the metrics refers to, for the metrics of `verdicts` whose list
  matches the old default list and holds a dimension reached through a foreign key."
  [verdicts :- [:sequential ::verdict]]
  (if-let [card-ids (not-empty (into []
                                     (comp (filter #(seq (:fk-dimension-ids %))) (map :card-id))
                                     verdicts))]
    (into #{}
          (mapcat #(metrics/dimension-ids-in-use % card-ids))
          (keys (methods metrics/dimension-ids-in-use)))
    #{}))

(mu/defn- read-only-card-ids :- [:set ::lib.schema.id/card]
  "The ids among `card-ids` of the Cards that remote sync keeps read-only in the worktree that the call runs in."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (let [card-id->collection-id (metrics.db/collection-ids-by-card-id card-ids)
        writable               (collection/remote-sync-writable-collection-ids (vals card-id->collection-id))]
    (into #{}
          (keep (fn [[card-id collection-id]]
                  (when-not (contains? writable collection-id)
                    card-id)))
          card-id->collection-id)))

(mr/def ::outcome
  "A verdict with what the cleanup does with the list: `:cleared?`, and, for a list that it keeps, the `:kept-list`."
  [:merge
   ::verdict
   [:map [:cleared? :boolean]]])

(mu/defn- left-as-it-is :- ::outcome
  "The outcome for the list of `verdict` when the cleanup leaves it as it is for `reason`: the list gets no write."
  [{:keys [card-id] :as verdict} :- ::verdict
   reason                        :- [:enum :remote-sync-read-only :changed-meanwhile]]
  (-> (dissoc verdict :cleaned)
      (assoc :cleared? false, :kept-list {:card-id card-id, :reason reason})))

(mu/defn- outcomes :- [:sequential ::outcome]
  "`verdicts`, each with what the cleanup does with its list."
  [verdicts :- [:sequential ::verdict]]
  (let [in-use    (in-use-dimension-ids verdicts)
        read-only (read-only-card-ids (mapv :card-id verdicts))]
    (mapv (fn [{:keys [card-id matches fk-dimension-ids] :as verdict}]
            (if (contains? read-only card-id)
              ;; No user can change the list of such a Card through the API, so the cleanup does not change it
              ;; either.
              (left-as-it-is verdict :remote-sync-read-only)
              (let [cleared? (clears? verdict in-use)]
                (cond-> (assoc verdict :cleared? cleared?)
                  (and matches (not cleared?))
                  (assoc :kept-list {:card-id       card-id
                                     :reason        (if (seq fk-dimension-ids) :fk-dimension-in-use :no-fk-dimension)
                                     :compared-with matches})))))
          verdicts)))

(mu/defn- changes :- [:sequential [:map
                                   [:id                 ::lib.schema.id/card]
                                   [:curated_dimensions [:maybe ::lib-metric.schema/curated-dimensions]]]]
  "The Card updates that the cleanup makes for `batch`, the outcomes of one batch: no list for a list that it
  clears, and the `:cleaned` list for a list that it keeps and that has one."
  [batch :- [:sequential ::outcome]]
  (into []
        (keep (fn [{:keys [card-id cleared? cleaned]}]
                (cond
                  cleared? {:id card-id, :curated_dimensions nil}
                  cleaned  {:id card-id, :curated_dimensions cleaned})))
        batch))

(mu/defn- save-changes! :- [:sequential ::outcome]
  "The outcomes of `verdicts`, the verdicts of one batch, after storing the lists that the cleanup stores for them. A
  metric that no longer stores the list that was examined gets no write, and the reason `:changed-meanwhile`."
  [verdicts :- [:sequential ::verdict]]
  ;; An exception that leaves the transaction rolls it back, so after a transient error, such as a deadlock or a
  ;; lock timeout, the transaction can run again. Not so inside a transaction of the caller on MySQL or H2: a
  ;; deadlock ends the caller's transaction there, and the batch fails.
  (retry/with-retry {:max-retries 3
                     :backoff-ms  [200 1600 2.0]
                     :retry-if    (fn [_result e] (mdb/transient-error? (mdb/db-type) e))
                     :on-retry    (fn [_result e]
                                    (log/warn e "Writing a batch of dimension lists again after an error"))}
    ;; The Cards of the batch that still store a list are locked first. What the cleanup does with their lists is
    ;; decided after that, from the lists that they store then and the references of explorations that the
    ;; transaction reads then. A list stored later waits for this write and replaces it. A reference stored later
    ;; can be missed.
    (t2/with-transaction [_conn]
      (let [current  (metrics.db/locked-curated-dimensions-by-card-id (mapv :card-id verdicts))
            changed? #(not= (:curated-dimensions %) (get current (:card-id %)))
            batch    (mapv #(cond-> % (changed? %) (left-as-it-is :changed-meanwhile)) (outcomes verdicts))]
        (when-let [batch-changes (not-empty (changes batch))]
          ;; No user edits the Cards here, so the write keeps `updated_at`, and as a `:sync` write it invalidates
          ;; no cached result.
          (card/update-cards! (mapv #(assoc % :updated_at :updated_at) batch-changes) {:writer :sync}))
        batch))))

(mu/defn- clean-up-batch! :- [:sequential ::outcome]
  "Examine the stored lists of the metric Cards with `card-ids`, one batch of a run, and unless `dry-run?` store
  what the cleanup makes of them. Returns the outcome for each list."
  [card-ids :- [:sequential ::lib.schema.id/card]
   dry-run? :- :boolean]
  ;; One metadata cache for the batch: its metrics share what is read of their tables, both when their lists are
  ;; computed and when the write reads each Card with its query.
  (lib-be/with-metadata-provider-cache
    (let [verdicts (examine-batch card-ids)]
      (if dry-run?
        (outcomes verdicts)
        (save-changes! verdicts)))))

(mu/defn- report-with-batch :- ::report
  "`report` with `batch`, the outcomes of one batch, counted in, listing at most `max-kept-lists` kept lists."
  [report         :- ::report
   batch          :- [:sequential ::outcome]
   max-kept-lists :- nat-int?]
  (reduce (fn [report {:keys [matches cleared? cleaned kept-list]}]
            (let [listed? (< (count (:kept-lists report)) max-kept-lists)]
              (cond-> (update report :lists inc)
                (= :default-list matches)             (update :default-list inc)
                (= :old-default-list matches)         (update :old-default-list inc)
                (= :fk-dimension-in-use
                   (:reason kept-list))               (update :old-default-list-in-use inc)
                cleared?                              (update :cleared inc)
                (not cleared?)                        (update :kept inc)
                (and cleaned (not cleared?))          (update :display-names-removed inc)
                kept-list                             (update-in [:kept-reasons (:reason kept-list)] (fnil inc 0))
                (and kept-list listed?)               (update :kept-lists conj kept-list)
                (and kept-list (not listed?))         (update :kept-lists-omitted inc))))
          report
          batch))

(def ^:private empty-report
  "The counts and the kept lists of the report of a run that has examined no list yet."
  {:lists                   0
   :default-list            0
   :old-default-list        0
   :old-default-list-in-use 0
   :cleared                 0
   :kept                    0
   :display-names-removed   0
   :kept-reasons            {}
   :kept-lists              []
   :kept-lists-omitted      0})

(mu/defn clean-up! :- ::report
  "Examine the curated dimension list of every metric that stores one, in the remote sync worktree that the call
  runs in, and return a report of what was done with the lists, or in a dry run would be done:

  - a list that matches the default list is cleared: the metric shows the same dimensions under the same ids;
  - a list that matches the old default list is cleared when it holds a dimension reached through a foreign key and
    no page or query of an exploration refers to such a dimension of the list. The metric then has the default
    list, without those dimensions and without a default dimension. Otherwise the list is kept: one that holds no
    such dimension can be a user's edit of the default list;
  - any other list is kept.

  A kept list keeps its entries, their order and their ids, and loses the display names that equal the column's own.
  Three kinds of list are kept as they are, whatever they hold: a list whose default lists cannot be computed, the
  list of a metric that remote sync keeps read-only in the worktree of the call, and, in a real run, a list that
  differs from the examined one when the run comes to write it.

  A stored list matches a default list when both hold the same entries in the same order, and each pair of entries
  agrees on the id, the name, the column, the display name that a reader sees, the description, the default
  temporal unit and the default flag.

  A write is not an edit of the Card: it keeps its `updated_at`. A real run writes over a list only when the metric
  still stores the list that the run examined. It holds a lock on the Card from that check until its write is
  committed, so a list that somebody stores in between is stored after the run's write, and replaces it. It reads
  the references of explorations once it holds the locks of a batch, and can miss a reference that is stored later.

  Running a real run again changes nothing, unless a metric stores a list that the first run did not examine, or
  something that a run decides from changed after the first run read it: a stored list, a default list of a metric
  or whether it can be computed, the dimensions that explorations refer to, or the metrics that remote sync keeps
  read-only.

  `options`:

  - `:dry-run?`, true by default: write nothing;
  - `:batch-size`, the number of metrics examined and written together;
  - `:max-kept-lists`, the most kept lists that the report lists one by one. The counts of the report include the
    kept lists beyond that number."
  ([]
   (clean-up! nil))
  ([{:keys [dry-run? batch-size max-kept-lists]
     :or   {dry-run? true, batch-size 50, max-kept-lists 1000}} :- [:maybe ::options]]
   ;; Each batch is written before the next one is examined, so that a list is written soon after its examination
   ;; and a write locks few Cards.
   (loop [after-id 0
          report   (assoc empty-report :dry-run dry-run?)]
     (if-let [card-ids (not-empty (metrics.db/curated-metric-card-ids after-id batch-size))]
       (recur (peek card-ids)
              (report-with-batch report (clean-up-batch! card-ids dry-run?) max-kept-lists))
       report))))
