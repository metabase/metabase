(ns metabase-enterprise.remote-sync.sync
  "Push and pull, which compare the documents of the tree the app DB last synced with (base), of the app DB (ours) and
  of the tip of the branch (theirs), a push committing what their merge keeps and a pull loading it into the app DB."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.dependencies.remote-sync-object :as deps.remote-sync-object]
   [metabase-enterprise.remote-sync.content :as content]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.dependencies :as remote-sync.dependencies]
   [metabase-enterprise.remote-sync.merge :as remote-sync.merge]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase-enterprise.remote-sync.settings :as remote-sync.settings]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.serialization.core :as serialization]
   [metabase.settings.core :as setting]
   [metabase.util :as u]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(mu/defn has-synced-content? :- :boolean
  "Whether the app DB holds any content in the scope of a Git sync pull."
  []
  (let [opts (remote-sync/synced-filter-opts)]
    (boolean (some #(remote-sync.db/synced-rows-exist? % opts) (remote-sync/synced-models)))))

(defn- fetch-tip!
  "Fetches `repo` and returns the version at the tip of `branch`, throwing when the branch is gone."
  [repo branch]
  (protocol/fetch! repo)
  (or (protocol/version repo branch)
      (throw (ex-info (tru "The branch {0} doesn''t exist in the repository any more. Switch to another branch." branch)
                      {:branch branch}))))

(defn- tip-state
  "The map [[state]] returns for a branch of `repo` whose tip is the fetched version `tip`."
  [repo tip base-version]
  (let [known? (and base-version (protocol/has-version? repo base-version))
        ours   (content/local-documents)
        base   (content/tree-documents repo (when known? base-version) ours)
        theirs (if (= tip base-version) base (content/tree-documents repo tip (merge ours base)))]
    {:tip                tip
     :base               base
     :ours               ours
     :theirs             theirs
     :remote-changed?    (not (content/same-documents? base theirs))
     :history-rewritten? (and (some? base-version) (not known?))}))

(defn state
  "What a push or pull of `branch` of `repo` compares, with `base-version` the version of the tree the app DB last
  synced with: the `:tip` version, the `:base`, `:ours` and `:theirs` documents, and whether the remote changed or its
  history was rewritten."
  [repo branch base-version]
  (tip-state repo (fetch-tip! repo branch) base-version))

(defn changed-keys
  "The keys of the entities whose documents differ between `a` and `b`, maps from key to document."
  [a b]
  (filterv #(not (content/same? (get a %) (get b %)))
           (into (set (keys a)) (keys b))))

(defn- file-ids
  "The git blob ids of the files of `docs` by path."
  [docs]
  (into {} (mapcat content/file-ids) (vals docs)))

(defn- commit!
  "Commits the files of the loaded `merged` documents whose blob ids differ from those of the `theirs` documents of the
  tip of `branch`, and deletes the files only `theirs` has, returning the new version, or nil when no file changes."
  [repo branch tip theirs merged message]
  (let [current (file-ids theirs)
        desired (file-ids merged)
        changed (filter #(some (fn [[path id]] (not= id (get current path))) (content/file-ids %)) (vals merged))
        changes (merge (into {} (mapcat content/files) changed)
                       (into {} (comp (remove desired) (map #(vector % nil))) (keys current)))]
    (when (seq changes)
      (protocol/commit! repo branch tip changes message))))

(defn- delete-rows!
  "Deletes the rows the loaded documents `ours` with the keys `ks` are exported from, each after the rows that depend on
  it."
  [ours ks]
  (doseq [{:keys [model keys]} (reverse (serialization/load-order ks #(mapv (comp content/entity ours) %)))]
    (serialization/delete! model (mapv (comp second :row ours) keys))))

(defn- apply!
  "Makes the app DB, whose documents are `ours`, hold the `merged` documents, documents of `repo`, loading the documents
  that change, returning how many entities changed."
  [repo ours merged]
  (let [ks      (changed-keys ours merged)
        loaded  (filterv #(contains? merged %) ks)
        removed (filterv #(not (contains? merged %)) ks)
        merged  (content/load-documents repo merged loaded)
        ours    (content/load-documents repo ours removed)]
    (serialization/with-import-transaction
      (when (seq loaded)
        (serialization/load-all loaded #(mapv (comp content/entity merged) %)))
      (when (seq removed)
        (delete-rows! ours removed)))
    (count ks)))

(defn- no-report
  "A progress reporter that reports nothing."
  [& _]
  nil)

(defn labels
  "The labels of the entities with the keys `ks`, from their documents in `a`, or else in `b`, documents of `repo`."
  [repo ks a b]
  (let [a (content/load-documents repo a ks)
        b (content/load-documents repo b ks)]
    (mapv #(remote-sync.merge/label % (get a %) (get b %)) ks)))

(defn- conflict
  "The result of a push or pull that the entities with the keys `conflicts` stop, labeled from `ours` or `theirs`,
  documents of `repo`."
  [repo conflicts ours theirs]
  {:status    :conflict
   :conflicts (labels repo conflicts ours theirs)})

(defn retry-when-changed
  "Calls `f`, again up to `retries` times (twice by default) when a synced row changed while it read the documents of
  the app DB, returning what it returns; `f` must read them all before it writes."
  ([f]
   (retry-when-changed f 2))
  ([f retries]
   (try
     (f)
     (catch clojure.lang.ExceptionInfo e
       (if (and (pos? retries) (deps.remote-sync-object/changed-exception? e))
         (retry-when-changed f (dec retries))
         (throw e))))))

(defn- push-once!
  "Pushes as [[push!]] does, once."
  [repo branch base-version {:keys [force? merge? message report] :or {report no-report}}]
  (let [{:keys [tip base ours theirs remote-changed?]} (state repo branch base-version)
        ours                       (content/assoc-paths (content/load-documents repo ours (keys ours)))
        {:keys [merged conflicts]} (if (and merge? (not force?))
                                     (remote-sync.merge/merge-documents base ours theirs)
                                     {:merged ours})
        merged                     (content/load-documents repo merged (keys merged))
        missing                    (remote-sync.dependencies/missing-dependencies merged)]
    (cond
      (and remote-changed? (not force?) (not merge?))
      {:status    :conflict
       :conflicts []
       :outcome   {:kind "remote-changed"}}

      (seq conflicts)
      (conflict repo conflicts ours theirs)

      (seq missing)
      {:status  :error
       :message (str/join " " missing)}

      :else
      (let [_       (report 0.5)
            version (serialization/with-import-transaction
                      (when merge?
                        (apply! repo ours merged))
                      (commit! repo branch tip theirs merged message))]
        {:status  :success
         :version (or version tip)
         :outcome (if version
                    {:kind "pushed" :count (count (changed-keys theirs merged))}
                    {:kind "push-skipped"})}))))

(defn push!
  "Pushes the synced content of the app DB to `branch` of `repo` with the commit `message`, overwriting a remote that
  changed since `base-version` when `force?`, merging it in, also into the app DB, when `merge?`, and stopping
  otherwise."
  [repo branch base-version options]
  (retry-when-changed #(push-once! repo branch base-version options)))

(defn- after-pull-opts
  "The synced filter options `opts` as a pull that loads the documents with the keys `loaded` leaves them: the Library,
  transforms and custom visualizations start to sync when the pull brings them, transforms unless an environment
  variable sets [[metabase-enterprise.remote-sync.settings/git-sync-transforms]], and custom visualizations unless
  one sets [[metabase-enterprise.remote-sync.settings/git-sync-custom-viz]]."
  [opts loaded]
  (let [{:keys [library-synced? transforms-synced? custom-viz-synced?]} (remote-sync/after-pull-synced-opts loaded)]
    (cond-> opts
      library-synced?
      (assoc :library-synced? true)

      (and transforms-synced? (not= :env (setting/get-raw-value-source :git-sync-transforms)))
      (assoc :transforms-synced? true)

      (and custom-viz-synced? (not= :env (setting/get-raw-value-source :git-sync-custom-viz)))
      (assoc :custom-viz-synced? true))))

(defn- unpushed-only-here?
  "Whether `ours`, the app DB documents, hold a row of a model whose spec has `:refuse-forced-delete-of-unpushed?`
  that neither `base`, the tree they last synced with, nor `theirs` holds: a row that was never pushed, such as a
  plugin uploaded before plugins started syncing."
  [base ours theirs]
  (some (fn [[model :as k]]
          (and (:refuse-forced-delete-of-unpushed? (remote-sync/spec model))
               (not (contains? base k))
               (not (contains? theirs k))))
        (keys ours)))

(def ^:private synced-opt->switch
  "The label of the switch in the Git integration settings that turns on each synced filter option."
  {:library-synced?    (deferred-tru "Sync the Library")
   :transforms-synced? (deferred-tru "Sync transforms")
   :custom-viz-synced? (deferred-tru "Sync custom visualizations")})

(defn- switches-to-turn-on
  "The quoted labels of the switches that turn on the synced filter options that `new-opts` turns on and `opts` doesn't."
  [opts new-opts]
  (let [turned-on (filter #(and (new-opts %) (not (opts %))) (keys synced-opt->switch))
        labels    (map #(str "\"" (synced-opt->switch %) "\"") turned-on)]
    (u/build-sentence labels :stop? false)))

(defn- deletes-unsynced-message
  "Why a forced pull stops when it would turn on the synced filter options that `new-opts` has and `opts` lacks, and
  how to keep the content that the pull would delete."
  [opts new-opts]
  (let [switches (switches-to-turn-on opts new-opts)]
    (if (= :read-only (remote-sync.settings/git-sync-type))
      (tru "Pulling would delete content that is only on this instance and doesn''t sync yet. To keep it, open the Git integration settings, switch to read-write, turn on {0}, and push before you pull."
           switches)
      (tru "Pulling would delete content that is only on this instance and doesn''t sync yet. To keep it, open the Git integration settings, unprotect the main branch if needed, turn on {0}, and push before you pull."
           switches))))

(defn- deletes-unpushed-message
  "Why a forced pull stops when it would delete content that [[unpushed-only-here?]] finds, and how to keep that
  content."
  []
  (if (= :read-only (remote-sync.settings/git-sync-type))
    (tru "Pulling would delete content that is only on this instance. Switch to read-write and push it first.")
    (tru "Pulling would delete content that is only on this instance. Unprotect the main branch in the Git integration settings and push it first.")))

(defn- pull-tip!
  "Pulls the content of `tip`, the fetched version at the tip of the branch, into the app DB with the options of
  [[pull!]], reading the documents even when `tip` is `base-version`."
  [repo tip base-version {:keys [force? report] :or {report no-report}}]
  (let [{:keys [base ours theirs]} (tip-state repo tip base-version)
        {:keys [merged conflicts]} (if force?
                                     {:merged theirs}
                                     (remote-sync.merge/merge-documents base ours theirs))
        changed?                   #(not (content/same? (get ours %) (get base %)))
        missing                    (when-not force?
                                     (remote-sync.dependencies/missing-dependencies
                                      (content/load-documents repo merged (filter changed? (keys merged)))
                                      changed?
                                      #(and (or (contains? ours %) (contains? base %))
                                            (not (contains? merged %)))))
        opts                       (remote-sync/synced-filter-opts)
        new-opts                   (after-pull-opts opts (filter #(contains? merged %) (changed-keys ours merged)))]
    (cond
      (seq conflicts)
      (conflict repo conflicts ours theirs)

      (and force?
           (not= opts new-opts)
           (some #(not (or (contains? ours %) (contains? theirs %))) (content/synced-keys new-opts)))
      {:status  :error
       :message (deletes-unsynced-message opts new-opts)}

      (and force?
           (remote-sync.settings/current-worktree-read-only?)
           (unpushed-only-here? base ours theirs))
      {:status  :error
       :message (deletes-unpushed-message)}

      (seq missing)
      {:status  :error
       :message (str/join " " missing)}

      :else
      (do (report 0.5)
          (let [changed (apply! repo ours merged)]
            (when (and (:transforms-synced? new-opts) (not (:transforms-synced? opts)))
              (remote-sync.settings/git-sync-transforms! true))
            (when (and (:custom-viz-synced? new-opts) (not (:custom-viz-synced? opts)))
              (remote-sync.settings/git-sync-custom-viz! true))
            {:status  :success
             :version tip
             :outcome (if (pos? changed) {:kind "pulled" :count changed} {:kind "pull-skipped"})})))))

(defn pull!
  "Pulls the content of `branch` of `repo` into the app DB, keeping its changes since `base-version` unless `force?`,
  and stops when the kept changes depend on content the pull removes; a pull that keeps them reads no documents when
  the tip of the branch is `base-version`."
  [repo branch base-version {:keys [force?] :as options}]
  (let [tip (fetch-tip! repo branch)]
    (if (and (= tip base-version) (not force?))
      {:status  :success
       :version tip
       :outcome {:kind "pull-skipped"}}
      (retry-when-changed #(pull-tip! repo tip base-version options)))))

(defn local-changes
  "The `{:key :status :doc}` of each synced entity of the app DB that changed since the `base` documents of the tree it
  last synced with: `create`, `update`, or `delete` for one `ours` lacks, with the loaded document of the side that has
  it, documents of `repo`."
  [repo base ours]
  (let [changed (changed-keys ours base)
        ours    (content/load-documents repo ours changed)
        base    (content/load-documents repo base changed)]
    (for [k changed]
      (if-let [doc (get ours k)]
        {:key k :status (if (contains? base k) "update" "create") :doc doc}
        {:key k :status "delete" :doc (get base k)}))))
