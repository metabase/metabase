;; The interface encapsulating the various search engine backends.
(ns metabase.search.engine
  (:require
   [clojure.string :as str]
   [metabase.app-db.core :as mdb]
   [metabase.search.hierarchy :as search.hierarchy]
   [metabase.search.settings :as settings]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(def ^:private default-engine-precedence
  "The engines to use as the default, in decreasing order of preference.
  The first supported one wins, unless overridden by the [[settings/search-engine]] setting."
  ;; The deprecated in-place engine is not listed, so that nothing chooses it, as the default or as a fallback, unless
  ;; the setting or a search asks for it.
  [:search.engine/semantic
   :search.engine/appdb])

(defmulti supported-engine?
  "Can this instance run the given engine?
  Implementations must be pure capability checks: app-db type, premium features, required infrastructure.
  They must not read [[settings/search-engine]], which selects among the supported engines."
  {:arglists '([engine])}
  identity
  :hierarchy #'search.hierarchy/hierarchy)

(defmethod supported-engine? :default [engine]
  (throw (ex-info (format "Unknown search engine: %s" engine)
                  {:engine engine})))

(defmulti has-index?
  "Whether `engine` may currently have an initialized index that needs updates or cleanup.
  Defaults conservatively to true (including for engines such as `:search.engine/semantic` where checking would add an
  extra probe). `:search.engine/appdb` overrides this via [[metabase.search.appdb.index/tracks-a-table?]]."
  {:arglists '([engine])}
  identity
  :hierarchy #'search.hierarchy/hierarchy)

(defmethod has-index? :default [_] true)

(defmulti dependencies
  "Engines whose indexes this engine needs in order to serve queries.
  Semantic, for example, mixes appdb results into its own and falls back to appdb when its index is unavailable."
  {:arglists '([engine])}
  identity
  :hierarchy #'search.hierarchy/hierarchy)

(defmethod dependencies :default [_] nil)

(defmulti results
  "Return a reducible of the search result matching a given query.

  An engine that applies its own row limit before filtering, so that search cannot see how many rows the limit cut,
  marks the result with `::truncated?` in its metadata when it reached that limit.

  When the engine has no index that can serve the query, it throws an ex-info with `:search/index-not-found? true`
  in its ex-data. Callers check it with `metabase.search.core/index-not-found?`."
  {:arglists '([search-context])}
  (fn [{:keys [search-engine on-engine]}]
    (when on-engine
      (on-engine search-engine))
    search-engine)
  :hierarchy #'search.hierarchy/hierarchy)

(defmulti model-set
  "Return a set of the models which have at least one result for the given query."
  {:arglists '([search-context])}
  :search-engine
  :hierarchy #'search.hierarchy/hierarchy)

(defmulti diagnose
  "Explain why `(expected-model, expected-id)` does not appear in the index/query stages this engine owns.
  Returns `{:type ..., :details ...}` for the first engine-owned stage that drops it
  (`:missing-from-index`, `:filtered`, or `:not-matching`), or `{:type :candidate, :details ...}` if the row passes
  every engine-owned stage. Returns `{:type :needs-ranked-search, ...}` when only the ranked search can decide, such
  as for a far vector hit under the `:floor` vector selection.
  Return `:needs-fallback-check` if this engine rejected the match but the fallback engine may return it.
  Engine-independent stages (`:not-searchable`, terminal `:matched`/`:ranked-out`) are handled by the caller in
  [[metabase.search.debug]].

  The `:filtered` `:details` `:excluded-by` value names the filter that dropped the row; shared keys (e.g. `:models`,
  `:creator-id`, `:archived`) are consistent across engines. Access-control exclusions are also reported under
  `:filtered` here — `:collection-permissions`/`:table-permissions`/`:permissions` (appdb) or `:permissions`
  (semantic) — and [[metabase.search.debug]] promotes those to `:not-permitted`; engines should check them before
  structural filters so access denial wins."
  {:arglists '([search-context expected-model expected-id])}
  (fn [{engine :search-engine} _ _] engine)
  :hierarchy #'search.hierarchy/hierarchy)

(defmulti score "For legacy search: perform the in-memory ranking"
  {:arglists '([search-context result])}
  (fn [{engine :search-engine} _]
    engine)
  :hierarchy #'search.hierarchy/hierarchy)

(defmethod score :default [_search-ctx result]
  {:result (dissoc result :score)
   :score  (:score result)})

(defmulti update!
  "Updates the existing search index by consuming the documents from the given reducible.
  Returns a map of the number of documents indexed in each model"
  {:arglists '([search-engine document-reducible])}
  (fn [search-engine _document-reducible]
    search-engine)
  :hierarchy #'search.hierarchy/hierarchy)

(defmulti delete!
  "Removes the documents from the search index.
  Returns a map of the number of documents deleted in each model"
  {:arglists '([search-engine model ids])}
  (fn [search-engine _model _ids]
    search-engine)
  :hierarchy #'search.hierarchy/hierarchy)

(defmulti init!
  "Ensure that the search index exists, and is ready to take search queries.
   Returns a map of the number of documents indexed in each model"
  {:arglists '([engine opts])}
  (fn [engine _opts]
    engine)
  :hierarchy #'search.hierarchy/hierarchy)

(defmulti reindex!
  "Perform a full refresh of the given engine's index."
  {:arglists '([engine opts])}
  (fn [engine _opts] engine)
  :hierarchy #'search.hierarchy/hierarchy)

(defmulti indexes-worktree?
  "Whether `engine` keeps an index of the remote sync worktree, other than the default one, that this thread
  works in, so that its writes there update it."
  {:arglists '([engine])}
  identity
  :hierarchy #'search.hierarchy/hierarchy)

(defmethod indexes-worktree? :default [_engine] false)

(defmulti serves-worktree?
  "Whether `engine` serves searches in the remote sync worktree, other than the default one, that this thread works in,
  from an active index of it."
  {:arglists '([engine])}
  identity
  :hierarchy #'search.hierarchy/hierarchy)

(defmethod serves-worktree? :default [_engine] false)

(defmulti sync-worktree-tracking!
  "Sync what `engine` tracks of the indexes of the remote sync worktree this thread works in with the app DB, so that
  [[serves-worktree?]] reflects the current state rather than a cached one.
  Returns nil."
  {:arglists '([engine])}
  identity
  :hierarchy #'search.hierarchy/hierarchy)

(defmethod sync-worktree-tracking! :default [_engine] nil)

(defmulti build-worktree-index!
  "Build the index of the remote sync worktree, other than the default one, that this thread works in, and
  make it active once it holds every document.
  Returns a map of the number of documents indexed in each model, or nil when `engine` keeps no index of worktrees or
  indexed no documents."
  {:arglists '([engine])}
  identity
  :hierarchy #'search.hierarchy/hierarchy)

(defmethod build-worktree-index! :default [_engine] nil)

(defmulti reset-tracking!
  "Stop tracking the current indexes. Used when resetting the appdb."
  {:arglists '([engine])}
  identity
  :hierarchy #'search.hierarchy/hierarchy)

(defmulti sync-from-restored-db!
  "Reconcile in-memory search state with what's currently in the database.
   Used after snapshot restore where the DB already contains valid index data.
   Engines that store their index in the appdb can skip reindexing."
  {:arglists '([engine])}
  identity
  :hierarchy #'search.hierarchy/hierarchy)

(defn known-engines
  "List the possible search engines defined for this version, whether this instance supports them or not."
  []
  ;; If we end up with more "abstract" nodes, we may want a better way to filter them out.
  (keys (dissoc (methods supported-engine?) :default)))

(defn known-engine?
  "Is the engine, or an engine it derives from, registered?"
  [engine]
  (let [registered? #(contains? (methods supported-engine?) %)]
    (boolean (some registered? (cons engine (search.hierarchy/ancestors engine))))))

(def ^:private warned-engine-values
  "Values already warned about, so misconfiguration warns once rather than on every call."
  (atom #{}))

(defn- warn-once! [value message]
  (when-not (contains? @warned-engine-values value)
    (swap! warned-engine-values conj value)
    (log/warn message)))

(def ^:private in-place-deprecation
  "The notice that the in-place engine is deprecated."
  "The in-place search engine is deprecated and will be removed in a future release.")

(defn warn-in-place-requested!
  "Warn, once per process, that a search asked for the deprecated in-place engine."
  []
  (warn-once! [:deprecated :request]
              (str in-place-deprecation " A search asked for it with the search_engine parameter, or the cookie that"
                   " parameter sets. Searches that ask for no engine use the default one.")))

(def ^:private legacy-engine-names
  "Renamed engines that may still arrive via old configuration or long-lived cookies."
  ;; When the in-place engine is removed (BOT-2874), `search_engine=in-place` must still be served, by the default
  ;; engine, as the API changelog promises, rather than rejected as unknown.
  {"fulltext" "appdb"})

(defn canonical-engine
  "Coerce an engine name (string or keyword) to its canonical engine keyword.
  Resolves legacy names and tolerates the qualified search.engine/ prefix the API echoes in responses.
  Every configuration and request boundary must canonicalize through this, so that engine identities
  compare with =.
  Malformed values yield an unknown engine named after the raw value, never an empty keyword."
  [value]
  (let [raw         (name value)
        stripped    (str/replace raw #"^search\.engine/" "")
        engine-name (if (str/blank? stripped) raw stripped)]
    (keyword "search.engine" (get legacy-engine-names engine-name engine-name))))

(defn- unconfigured-default-engine
  "The engine that would serve search with no engine configured, or appdb when none is registered yet."
  []
  (or (first (filter supported-engine? (filter known-engine? default-engine-precedence)))
      :search.engine/appdb))

(defn warn-in-place-configured!
  "Warn when the search-engine setting names the deprecated in-place engine, in any spelling, with how to stop using
  it. The value can come from `MB_SEARCH_ENGINE`, or from an app DB row stored before the setting became read-only,
  which nothing can now change, but which the environment variable overrides.
  When both say in-place, unsetting the variable would leave the stored row in effect, so the advice is the app DB's."
  []
  (when (= :search.engine/in-place (some-> (settings/configured-search-engine) canonical-engine))
    (log/warn (str in-place-deprecation
                   (if (and (= :env (settings/configured-search-engine-source))
                            (not= :search.engine/in-place (some-> (settings/stored-search-engine) canonical-engine)))
                     " Unset MB_SEARCH_ENGINE to use the default engine."
                     (str " It is configured in the app database, where it can no longer be changed. Set"
                          " MB_SEARCH_ENGINE to " (name (unconfigured-default-engine)) ", which overrides it,"
                          " to use the default engine."))))))

(defn- validated-engine
  "Coerce a configured engine name to a known engine keyword.
  Unknown values return nil with a one-time warning, so a typo in MB_SEARCH_ENGINE cannot break search."
  [value]
  (when value
    (let [engine (canonical-engine value)]
      (if (known-engine? engine)
        engine
        (warn-once! value (format "Ignoring unknown search engine: %s" value))))))

(defn- configured-engine []
  ;; The raw setting value, not the public getter: [[settings/search-engine]] resolves its default via
  ;; [[default-engine]], so reading it here would recurse.
  (validated-engine (settings/configured-search-engine)))

(mr/def ::engine
  "A search.engine keyword, as [[canonical-engine]] returns it. Registration is checked separately."
  [:qualified-keyword {:namespace :search.engine}])

(mu/defn- supported-engines* :- [:sequential ::engine]
  "The supported engines in preference order, starting with `configured` if supported."
  [configured :- [:maybe ::engine]]
  ;; Settings can be read before metabase.search.init registers the engine implementations.
  (let [candidates (cond->> default-engine-precedence
                     configured (cons configured))]
    (filter supported-engine? (filter known-engine? (distinct candidates)))))

(defn supported-engines
  "List the supported engines in preference order, starting with the configured engine if supported."
  []
  (supported-engines* (configured-engine)))

(defn additional-engines
  "The supported engines force-enabled by [[settings/additional-search-engines]]."
  []
  (->> (settings/additional-search-engines)
       (map str/trim)
       (remove str/blank?)
       (keep validated-engine)
       (filter supported-engine?)))

(defmulti disjunction
  "Given multiple terms to search for, reduce this to a search expression that matches any of them in a single search.
   If this is not possible, return a list of terms to be searched for separately."
  {:arglists '([search-engine terms])}
  (fn [search-engine _terms] search-engine)
  :hierarchy #'search.hierarchy/hierarchy)

(mu/defn- default-engine* :- [:maybe ::engine]
  "The configured engine when supported, otherwise the first supported engine in the precedence."
  [configured :- [:maybe ::engine]]
  (let [default (first (supported-engines* configured))]
    (when (and configured (not= configured default))
      (warn-once! [:unsupported configured]
                  (format "Configured search engine %s is not supported on this instance, using %s instead"
                          configured default)))
    default))

(defn default-engine
  "The engine that serves requests with no explicit engine argument.
  The configured override when supported, otherwise the first supported engine in the precedence."
  []
  (default-engine* (configured-engine)))

(defn default-selection
  "The default engine, from one read of the setting.
  Returns `:default`, and `:mismatch?`, which is true when the setting names an unknown or unsupported engine."
  []
  (let [raw        (settings/configured-search-engine)
        configured (validated-engine raw)
        default    (default-engine* configured)]
    {:default   default
     :mismatch? (and (some? raw)
                     (or (nil? configured) (not= configured default)))}))

(defn log-resolution!
  "Log the engine that serves search."
  []
  (log/infof "Search will be served by the %s engine" (default-engine)))

(defn active-engines
  "The engines for which we maintain an index, default engine first.
  The default engine and any [[settings/additional-search-engines]], plus their supported [[dependencies]].
  Excludes :search.engine/in-place, which does not use an index.
  Pass `default` to stay consistent with an earlier read of [[default-engine]]. When it is nil, there are none."
  ([] (active-engines (default-engine)))
  ([default]
   (if default
     (->> (concat [default] (additional-engines))
          (mapcat #(cons % (filter supported-engine? (filter known-engine? (dependencies %)))))
          distinct
          (remove #{:search.engine/in-place}))
     [])))

(defn writing-engines
  "The active engines whose indexes a write in this thread's remote sync worktree updates.
  When this thread works in one non-default worktree, those are the ones that keep an index of it, see
  [[indexes-worktree?]]; otherwise, every one."
  []
  (cond->> (active-engines)
    (mdb/non-default-worktree?) (filter indexes-worktree?)))

(defn any-indexed?
  "Whether any writing search engine for this thread's worktree may currently have an initialized index.
  See [[has-index?]] for the conservative default."
  []
  (boolean (some has-index? (writing-engines))))

(defn engine-status
  "Whether the engine can serve queries, and if not, why: :ok, :unknown, :unsupported, or :inactive.
  In-place needs no index, so it serves whenever supported.
  Other engines must be in `active`, which defaults to [[active-engines]].
  Pass a snapshot to judge several engines against the same one.
  Membership is exact: callers must resolve engine aliases before asking."
  ([engine] (engine-status engine nil))
  ([engine active]
   ;; Read `active` last: probing for it can hit the app DB, and these cases do not need it.
   (cond
     (not (known-engine? engine))                          :unknown
     (not (supported-engine? engine))                      :unsupported
     (= engine :search.engine/in-place)                    :ok
     (contains? (set (or active (active-engines))) engine) :ok
     :else                                                 :inactive)))

(defn fallback-engine
  "The engine to mix results with and fall back to when `engine` cannot serve alone.
  Prefers engines with a maintained index over merely supported ones."
  [engine]
  (u/seek #(not= engine %) (concat (active-engines) (supported-engines))))

(defmethod disjunction :default [_ terms] terms)

(defmethod disjunction nil [_ terms]
  (disjunction (default-engine) terms))
