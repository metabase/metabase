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
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(mu/defn has-synced-content? :- :boolean
  "Whether the app DB holds any content in the scope of a Git sync pull."
  []
  (let [opts (deps.remote-sync-object/synced-filter-opts)]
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
  tip of `branch`, and deletes the files only `theirs` has, as `author` (see [[protocol/commit!]]), returning the new
  version, or nil when no file changes."
  [repo branch tip theirs merged message author]
  (let [current (file-ids theirs)
        desired (file-ids merged)
        changed (filter #(some (fn [[path id]] (not= id (get current path))) (content/file-ids %)) (vals merged))
        changes (merge (into {} (mapcat content/files) changed)
                       (into {} (comp (remove desired) (map #(vector % nil))) (keys current)))]
    (when (seq changes)
      (protocol/commit! repo branch tip changes message author))))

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
  [repo branch base-version {:keys [force? merge? message author report] :or {report no-report}}]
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
                      (commit! repo branch tip theirs merged message author))]
        {:status  :success
         :version (or version tip)
         :outcome (if version
                    {:kind "pushed" :count (count (changed-keys theirs merged))}
                    {:kind "push-skipped"})}))))

(defn push!
  "Pushes the synced content of the app DB to `branch` of `repo` with the commit `message` by `author` (see
  [[protocol/commit!]]), overwriting a remote that changed since `base-version` when `force?`, merging it in, also into
  the app DB, when `merge?`, and stopping otherwise."
  [repo branch base-version options]
  (retry-when-changed #(push-once! repo branch base-version options)))

(defn- after-pull-opts
  "The synced filter options `opts` as a pull that loads the documents with the keys `loaded` leaves them: the Library
  and transforms start to sync when the pull brings them, transforms unless an environment variable sets
  `git-sync-transforms`."
  [opts loaded]
  (let [{:keys [library-synced? transforms-synced?]} (remote-sync/after-pull-synced-opts loaded)]
    (cond-> opts
      library-synced?
      (assoc :library-synced? true)

      (and transforms-synced? (not= :env (setting/get-raw-value-source :git-sync-transforms)))
      (assoc :transforms-synced? true))))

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
        opts                       (deps.remote-sync-object/synced-filter-opts)
        new-opts                   (after-pull-opts opts (filter #(contains? merged %) (changed-keys ours merged)))]
    (cond
      (seq conflicts)
      (conflict repo conflicts ours theirs)

      (and force?
           (not= opts new-opts)
           (some #(not (or (contains? ours %) (contains? theirs %))) (content/synced-keys new-opts)))
      {:status  :error
       :message (tru "The repository has a Library or transforms that don''t sync here yet, and pulling them would delete Library content or transforms that are only on this instance. Switch to read-write, sync the Library and transforms, and push them first.")}

      (seq missing)
      {:status  :error
       :message (str/join " " missing)}

      :else
      (do (report 0.5)
          (let [changed (apply! repo ours merged)]
            (when (and (:transforms-synced? new-opts) (not (:transforms-synced? opts)))
              (remote-sync.settings/git-sync-transforms! true))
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
  "The `{:key :status :doc :before :after}` of each synced entity of the app DB that changed since the `base`
  documents of the tree it last synced with: `create`, `update`, or `delete` for one `ours` lacks, with the loaded
  document of the side that has it, and those of the last sync and now, nil on the side that lacks it, documents of
  `repo`."
  [repo base ours]
  (let [changed (changed-keys ours base)
        ours    (content/load-documents repo ours changed)
        base    (content/load-documents repo base changed)]
    (for [k changed
          :let [before (get base k)
                after  (get ours k)]]
      {:key    k
       :status (cond (nil? after) "delete" before "update" :else "create")
       :doc    (or after before)
       :before before
       :after  after})))

(defn- revert-problems
  "For people, how putting back the entities with the keys `ks` as the `base` documents of the last sync have them,
  which makes the app DB, whose documents are `ours`, hold `merged`, would break a reference: an entity put back that
  uses one the app DB no longer syncs, or an entity changed since the last sync that uses one the revert deletes, all
  documents of `repo`."
  [repo base ours merged ks]
  (let [reverted (set ks)
        restored (filterv #(contains? merged %) ks)
        deleted  (into #{} (remove #(contains? merged %)) ks)
        changed  (when (seq deleted)
                   (filterv #(and (not (reverted %)) (not (content/same? (get merged %) (get base %)))) (keys merged)))
        merged   (content/load-documents repo merged (concat restored changed))
        gone     (remote-sync.dependencies/escaped-dependencies merged (set restored) (constantly true))
        broken   (when (seq deleted)
                   (remote-sync.dependencies/escaped-dependencies merged (set changed) deleted))
        others   (into (set (keys gone)) (keys broken))
        ours     (content/load-documents repo ours (filter #(contains? ours %) others))
        base     (content/load-documents repo base (filter #(contains? base %) others))
        label    #(str "\"" (apply remote-sync.merge/label % (filter :entity [(get merged %) (get ours %) (get base %)])) "\"")
        names    #(str/join ", " (map label (sort-by str %)))]
    (concat
     (for [[k referrers] gone]
       (tru "{0} uses {1}, which was deleted or stopped syncing since the last sync. Revert {2} first."
            (names referrers) (label k) (label k)))
     (for [[k referrers] broken]
       (tru "{0} uses {1}, which reverting would delete. Revert {2} first, or remove {3} from it."
            (names referrers) (label k) (names referrers) (label k))))))

(defn- revert-once!
  "Reverts as [[revert!]] does, once."
  [repo base-version ks]
  (let [ours    (content/local-documents)
        base    (content/tree-documents repo base-version ours)
        ks      (filterv #(not (content/same? (get ours %) (get base %))) (distinct ks))
        merged  (reduce (fn [docs k]
                          (if-let [doc (get base k)]
                            (assoc docs k doc)
                            (dissoc docs k)))
                        ours
                        ks)
        problems (revert-problems repo base ours merged ks)]
    (if (seq problems)
      {:status :error :message (str/join " " problems)}
      {:status :success :count (if (seq ks) (apply! repo ours merged) 0)})))

(defn revert!
  "Discards the changes since the last sync, at `base-version` of `repo`, of the synced entities with the keys `ks`:
  loads their documents of that version into the app DB, and deletes those added since. Stops when that would leave a
  synced entity using one that is gone, returning `{:status :error :message}`, and otherwise returns `{:status
  :success :count}`, how many entities changed. Changes nothing else, and the app DB still syncs from `base-version`."
  [repo base-version ks]
  (retry-when-changed #(revert-once! repo base-version ks)))
