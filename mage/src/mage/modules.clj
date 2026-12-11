(ns mage.modules
  (:require
   [cheshire.core :as json]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.set :as set]
   [clojure.string :as str]
   [dev.module-explorer :as module-explorer]
   [hooks.common.modules :as modules]
   [mage.be-dev :as be-dev]
   [mage.color :as c]
   [mage.util :as u]))

(set! *warn-on-reflection* true)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic ^:private *github-output-only?* false)

(def default-modules-which-trigger-drivers
  "Modules that, when affected by changes, should trigger driver tests."
  '#{driver transforms})

(def modules-triggering-cloud-drivers
  "Modules not only trigger driver tests, but run cloud drivers as well. Can be duplicative to driver triggers."
  '#{query-processor transforms
     enterprise/transforms enterprise/transforms.python enterprise/workspaces})

;;; TODO (Cam 2025-11-07) changes to test files should only cause us to run tests for that module as well, not
;;; everything that depends on that module directly or indirectly in `src`
(defn- file->ns-symbol [filename]
  (when (re-find #"^(?:(?:src|test)/metabase|enterprise/backend/(?:src|test)/metabase_enterprise)/" filename)
    (-> filename
        (str/replace #"^(?:enterprise/backend/)?(?:src|test)/" "")
        (str/replace #"\.[^./]+$" "")
        (str/replace "/" ".")
        (str/replace "_" "-")
        symbol)))

(defn- file->module [prefix->module filename]
  (or
   (some->> (file->ns-symbol filename) (modules/declared-module prefix->module))
   ;; otherwise a file inside a directory belongs to the (undeclared) module that directory names
   (when-let [[_match module] (re-matches #"^(?:(?:src)|(?:test))/metabase/([^/]+)/.*$" filename)]
     (symbol (str/replace module #"_" "-")))
   (when-let [[_match module] (re-matches #"^enterprise/backend/(?:(?:src)|(?:test))/metabase_enterprise/([^/]+)/.*$" filename)]
     (symbol "enterprise" (str/replace module #"_" "-")))))

(defn- read-modules-config []
  (-> (with-open [r (java.io.PushbackReader. (java.io.FileReader. ".clj-kondo/config/modules/config.edn"))]
        (edn/read r))
      :metabase/modules))

(defn- updated-files->updated-modules [updated-files]
  (let [prefix->module (modules/build-prefix->module (read-modules-config))]
    (into (sorted-set)
          (keep #(file->module prefix->module %))
          updated-files)))

(def ^:private backend-test-source-file-extensions
  [".clj" ".cljc"])

(defn- module->test-paths [modules-config module]
  (let [prefix->module (modules/build-prefix->module modules-config)
        path-prefix    (modules/module-dir modules-config module "test")
        test-dir       (io/file path-prefix)
        test-files     (concat
                        (for [extension backend-test-source-file-extensions
                              :let      [file (io/file (str path-prefix "_test" extension))]
                              :when     (.isFile file)]
                          file)
                        (when (.isDirectory test-dir)
                          (for [file (file-seq test-dir)
                                :when (and (.isFile ^java.io.File file)
                                           (some #(str/ends-with? (str file) %)
                                                 backend-test-source-file-extensions))]
                            file)))]
    (into (sorted-set)
          (comp (filter #(= module (file->module prefix->module (str %))))
                (map str))
          test-files)))

(defn- dependencies
  "Read out the Kondo config for the modules linter; return a map of module => set of modules it directly depends on."
  []
  (let [config (-> (read-modules-config)
                   ;; ignore the config for [[metabase.connection-pool]] which comes from one of our libraries.
                   (dissoc 'connection-pool))]
    (into (sorted-map)
          (map (fn [[k config]]
                 [k (:uses config)]))
          config)))

(defn- direct-dependents
  "Set of modules that directly depend on `module`."
  [deps module]
  (into (sorted-set)
        (keep (fn [[a-module module-deps]]
                (when (or (= module-deps :any)
                          (contains? module-deps module))
                  a-module)))
        deps))

(comment
  (direct-dependents (dependencies) 'driver))

(defn- indirect-dependents
  "Set of modules that either directly or indirectly depend on `module`."
  ([deps module]
   (indirect-dependents deps module (sorted-set)))
  ([deps module acc]
   (let [module-deps (direct-dependents deps module)
         new-deps (set/difference module-deps acc)
         acc (into acc new-deps)]
     (reduce
      (fn [acc new-dep]
        (indirect-dependents deps new-dep acc))
      acc
      new-deps))))

(def driver-test-exemptions
  "Modules whose changes don't count as reaching the driver-test triggers, though the triggers depend on them.
  An exemption covers the module's submodules too, except those in [[driver-test-opt-ins]]."
  '#{analytics
     api
     api-keys
     api-scope
     appearance
     audit-app
     auth-provider
     batch-processing
     change-log
     channel
     collection-items
     collections
     content-verification
     core.initialization-status
     core.version
     dashboards
     data-apps
     documents
     embedding
     enterprise/transforms
     events
     explorations
     formatter
     funnysql
     geojson
     indexed-entities
     interestingness
     lib.types
     measures
     metabot
     notification
     permissions
     premium-features
     public-sharing
     pulse
     queue-listener
     remote-sync
     request
     sample-data
     search
     segments
     server
     session
     settings
     setup
     sso
     staleness
     startup
     system
     task
     tiles
     timeline
     tracing
     transforms.feature-gating
     users
     util
     warehouses.schema
     warehouses.secrets
     workspaces
     xrays})

(def driver-test-opt-ins
  "Submodules of [[driver-test-exemptions]] that their exemption doesn't cover, so their changes count again.
  An opt-in covers the module's own submodules too."
  '#{users.tenants
     util.graph})

(def ^:private driver-test-rules
  "The trigger, exemption and opt-in sets that [[driver-deps-affected?]] uses by default."
  {:triggers   (set/union default-modules-which-trigger-drivers modules-triggering-cloud-drivers)
   :exemptions driver-test-exemptions
   :opt-ins    driver-test-opt-ins})

(defn- listed-decision
  "How `rules`, shaped like [[driver-test-rules]], list `module` itself.
  Returns `:exempt` for an exemption, `:included` for an opt-in or a trigger, and nil for an unlisted module."
  [{:keys [triggers exemptions opt-ins]} module]
  ;; Exemptions come first, so a module that is both a trigger and an exemption, such as
  ;; `enterprise/transforms`, stays exempt.
  (cond
    (contains? exemptions module)                               :exempt
    (or (contains? opt-ins module) (contains? triggers module)) :included))

(defn- driver-exempt?
  "Whether `rules`, shaped like [[driver-test-rules]], leave changes to `module` out of [[driver-deps-affected?]].
  The nearest listed module among `module` and its ancestors decides."
  [deps rules module]
  (= :exempt (some #(listed-decision rules %) (modules/lineage deps module))))

(defn driver-test-rule-problems
  "Mistakes in `rules`, shaped like [[driver-test-rules]], against the module graph `deps`.
  Returns one map per mistake, with the `:module` and a `:type`.
  The type is `:undeclared` for an exemption or opt-in missing from `deps`.
  It is `:redundant-exemption` or `:redundant-opt-in` for an entry that its module's decision doesn't need."
  [deps {:keys [exemptions opt-ins] :as rules}]
  ;; Comparing [[driver-exempt?]] with and without the entry covers a module listed more than once, such as a trigger
  ;; that is also an exemption.
  (let [redundant? (fn [rule-set module]
                     (= (driver-exempt? deps rules module)
                        (driver-exempt? deps (update rules rule-set disj module) module)))]
    (concat
     (for [module (sort-by str (concat exemptions opt-ins))
           :when  (not (contains? deps module))]
       {:type :undeclared, :module module})
     (for [module (sort-by str exemptions)
           :when  (redundant? :exemptions module)]
       {:type :redundant-exemption, :module module})
     (for [module (sort-by str opt-ins)
           :when  (redundant? :opt-ins module)]
       {:type :redundant-opt-in, :module module}))))

(defn- affected-modules
  "Set of modules that are direct or indirect dependents of `modules`, and thus are affected by changes to them.
   Includes the changed modules themselves (a module is always affected by its own changes)."
  [deps modules]
  (let [sorted-modules (into (sorted-set) modules)]
    (into sorted-modules
          (mapcat (partial indirect-dependents deps))
          modules)))

(defn- unaffected-modules
  "Set of modules in `deps` that changes to `modules` do not affect."
  [deps modules]
  (set/difference
   (into (sorted-set) (keys deps))
   (affected-modules deps modules)))

(comment
  (unaffected-modules (dependencies) '#{enterprise/billing}))

(defn driver-deps-affected?
  "Returns true if any trigger in `rules` is affected by the changed `modules`.
  Changed modules that [[driver-exempt?]] exempts are left out.
  The 1-arity and 2-arity use [[driver-test-rules]].
  Throws when a trigger is not a declared module."
  ([modules]
   (driver-deps-affected? (dependencies) modules))
  ([deps modules]
   (driver-deps-affected? deps modules driver-test-rules))
  ([deps modules {:keys [triggers] :as rules}]
   ;; Fail clearly when a renamed trigger is missing from the config.
   (when-let [missing (seq (remove #(contains? deps %) triggers))]
     (throw (ex-info (str "Driver-trigger module(s) not declared in the module config: "
                          (pr-str missing))
                     {:missing missing})))
   (let [affected (affected-modules deps (remove #(driver-exempt? deps rules %) modules))]
     (boolean (some affected triggers)))))

(defn unreached-driver-test-exemptions
  "Exemptions in `rules`, shaped like [[driver-test-rules]], that skip no driver tests in the module graph `deps`.
  No trigger depends on such a module, or on a submodule that its exemption covers.
  These are warnings rather than [[driver-test-rule-problems]], so that dropping a dependency never fails a build."
  [deps {:keys [exemptions triggers] :as rules}]
  (let [decider  (fn [module]
                   (some #(when (listed-decision rules %) %) (modules/lineage deps module)))
        covered  (group-by decider (keys deps))
        reached? (fn [module]
                   (some (affected-modules deps [module]) triggers))]
    (for [module (sort-by str exemptions)
          :when  (and (contains? deps module)
                      (not-any? reached? (covered module)))]
      module)))

(defn- changes-important-file-for-drivers?
  "Whether we should always run driver tests because `updated-files` touches something important like
  `deps.edn`."
  [updated-files]
  (some (fn [filename]
          (when (or (str/includes? filename "deps.edn")
                    (str/includes? filename "modules/drivers/"))
            (when-not *github-output-only?*
              (println (str "Running driver tests because " (pr-str filename) " was changed")))
            filename))
        updated-files))

(declare driver-tests-needed?)

(defn- print-updated-and-unaffected-modules [deps updated needed?]
  (let [unaffected (unaffected-modules deps updated)]
    (println "These modules have changed:" (pr-str updated))
    (println)
    (println)
    (println "These are all the modules are unaffected by these changes:" (pr-str unaffected))
    (println)
    (println)
    (println "(By unaffected, this means these modules do not have a direct or indirect dependency on the modules that have been changed.)")
    (println)
    (println)
    (println (if needed?
               (c/red "Driver tests " (c/bold "MUST be run") ".")
               (c/green "Driver tests " (c/bold "CAN be skipped") "")))))

(defn cli-print-affected-modules
  "CLI entry point: print modules affected by changes since `git-ref`, plus driver-test guidance."
  [[git-ref, :as _command-line-args]]
  (let [modules-config (read-modules-config)
        deps           (dependencies)
        updated-files  (u/updated-files (or git-ref "master"))
        updated        (updated-files->updated-modules updated-files)
        affected       (affected-modules deps updated)]
    (print-updated-and-unaffected-modules deps updated (driver-tests-needed? deps updated-files updated))
    (println)
    (println)
    (println "You can run tests for these modules and all downstream modules as follows:")
    (println)
    (println)
    (printf "clojure -X :dev:ee:ee-dev:test :only '%s'\n"
            (pr-str (into [] (mapcat #(module->test-paths modules-config %)) affected)))
    (flush)
    (u/exit 0)))

;;;; =============================================================================
;;;; CODEOWNERS
;;;; =============================================================================

;;;; The generated block in `.github/CODEOWNERS` sits between BEGIN/END markers.
;;;; Its lines come from [[codeowners-entries]].
;;;; Its text depends only on config.edn and team.json; the one disk read refuses an opted-in module with no code.
;;;; Lines outside the markers are hand-maintained.

(def ^:private codeowners-path ".github/CODEOWNERS")
(def ^:private team-config-path ".github/team.json")

(def ^:private codeowners-begin-marker
  "# ===== BEGIN generated module ownership (./bin/mage update-codeowners) =====")

(def ^:private codeowners-end-marker
  "# ===== END generated module ownership =====")

(def ^:private tree->root-file-suffix
  "Each tree an opted-in module owns => the suffix added to the module's directory to match its root namespace file.
  Examples: `src/metabase/driver.*` and `test/metabase/driver_test.*`."
  (array-map "src"  ".*"
             "test" "_test.*"))

(defn- read-team->codeowner
  "Team name => the `codeowner` value in team.json, for each team that has the field, whatever its value."
  []
  (into {}
        (keep (fn [{:keys [name] :as team}]
                (when (contains? team :codeowner)
                  [name (:codeowner team)])))
        (:teams (json/parse-string (slurp team-config-path) true))))

(defn- valid-codeowner?
  "Whether `value` is one GitHub handle, such as `@metabase/metabot` or `@someone`, and nothing else."
  [value]
  (and (string? value)
       (some? (re-matches #"@[A-Za-z0-9-]+(?:/[A-Za-z0-9._-]+)?" value))))

(defn- has-source?
  "Whether `src-dir` exists as a directory, or a root namespace file sits next to where it would be."
  [src-dir]
  (or (.isDirectory (io/file ^String src-dir))
      (some #(.isFile (io/file (str src-dir %))) [".clj" ".cljc"])))

(defn- path-within?
  "Whether `path` is `dir` or sits inside it."
  [dir path]
  (or (= dir path)
      (str/starts-with? path (str dir "/"))))

(defn- opts-in?
  "Whether `module` sets `:codeowners true`."
  [modules-config module]
  (true? (get-in modules-config [module :codeowners])))

(defn- nearest-entry
  "The entry of `entries` nearest around `src-dir`, or nil."
  [entries src-dir]
  ;; Entries come parent first, so the last one around `src-dir` is the nearest.
  (last (filter #(path-within? (:src-dir %) src-dir) entries)))

(defn- deciding-ancestor
  "The nearest ancestor of `module` of the same team that sets `:codeowners`, or nil."
  [modules-config module]
  (let [team (modules/module-team modules-config module)]
    (->> (rest (modules/lineage modules-config module))
         (filter #(and (contains? (get modules-config %) :codeowners)
                       (= team (modules/module-team modules-config %))))
         first)))

(defn- declines?
  "Whether `module` sets `:codeowners false`, or leaves it unset under a [[deciding-ancestor]] that does."
  [modules-config module]
  (let [cfg (get modules-config module)]
    (false? (:codeowners (if (contains? cfg :codeowners)
                           cfg
                           (get modules-config (deciding-ancestor modules-config module)))))))

(defn- codeowners-entries
  "One entry per module the block must name, in block order.
  Each is `{:module, :src-dir, :team, :handle, :opted-in?, :declined?, :patterns}`.
  A module's src and test code go to its team's handle when it, or an opted-in module around it, belongs to that team.
  Inside an opted-in module's directory, a nested module of another team is otherwise unowned, with a `nil` handle,
  and so is one that [[declines?]].
  An opted-in module always gets an entry.
  Another module gets one only where the nearest entry around it would give its code a different owner.
  Only `:codeowners true` opts in; [[codeowners-config-problems]] reports any value but `true` or `false`."
  [modules-config team->codeowner]
  ;; config.edn's `codeowners` section states this rule for module authors; change the two together.
  (reduce
   (fn [entries module]
     (let [team      (modules/module-team modules-config module)
           src-dir   (modules/module-dir modules-config module "src")
           owners    (filter #(and (:opted-in? %) (path-within? (:src-dir %) src-dir)) entries)
           opted-in? (opts-in? modules-config module)
           declined? (declines? modules-config module)
           handle    (when (and (not declined?)
                                (or opted-in? (some #(= team (:team %)) owners)))
                       (get team->codeowner team))]
       (cond-> entries
         (or opted-in?
             (and (seq owners) (not= handle (:handle (nearest-entry entries src-dir)))))
         (conj {:module    module
                :src-dir   src-dir
                :team      team
                :handle    handle
                :opted-in? opted-in?
                :declined? declined?
                :patterns  (for [[tree suffix] tree->root-file-suffix
                                 :let          [dir (modules/module-dir modules-config module tree)]
                                 pattern       [dir (str dir suffix)]]
                             pattern)}))))
   []
   ;; CODEOWNERS applies the last matching pattern, so a nested module's entry must follow its parent's. Sorting by
   ;; source path does that, and the test tree mirrors the source tree.
   (sort-by #(modules/module-dir modules-config % "src") (keys modules-config))))

(defn- uncovered-nested-problems
  "An `:uncovered-nested` problem (`:module`, `:team`, `:ancestor`, `:src-dir`) for each module with code that leaves
  `:codeowners` unset, whose nearest ancestor of its own team that sets it opts in, and that is not owned by that
  team, because its code lies outside every entry of `entries` that would give it to the team."
  [modules-config team->codeowner source? entries]
  (for [[module cfg] (sort-by key modules-config)
        :when        (not (contains? cfg :codeowners))
        :let         [team     (modules/module-team modules-config module)
                      src-dir  (modules/module-dir modules-config module "src")
                      ;; An ancestor that declines settles its descendants too.
                      decider  (deciding-ancestor modules-config module)
                      owner    (:handle (nearest-entry entries src-dir))]
        :when        (and (opts-in? modules-config decider)
                          (not= owner (get team->codeowner team))
                          (source? src-dir))]
    {:type :uncovered-nested, :module module, :team team, :ancestor decider, :src-dir src-dir}))

(defn- codeowners-config-problems
  "Problems with the modules' `:codeowners` settings, as maps keyed by `:type`, all of them in one run.
  Each module problem has `:module`.
  An `:unknown-value` adds `:value`, a `:no-codeowner` adds `:team`, and a `:no-source` adds `:src-dir`.
  A team whose codeowner is not one GitHub handle gives a single `:bad-codeowner` (`:team`, `:value`, `:modules`).
  A module left unowned by an opted-in ancestor of its team gives an [[uncovered-nested-problems]] problem.
  The predicate `source?` takes a module's src directory and says whether its code is there, and `entries` are the
  modules' [[codeowners-entries]], built when not given."
  ([modules-config team->codeowner source?]
   (codeowners-config-problems modules-config team->codeowner source?
                               (codeowners-entries modules-config team->codeowner)))
  ([modules-config team->codeowner source? entries]
   (let [modules  (for [[module cfg] (sort-by key modules-config)
                        :when        (contains? cfg :codeowners)]
                    module)
         ;; `false` declines, so it needs no codeowner or code. Any other value may be a mistyped `true`.
         declined (into #{} (filter #(false? (get-in modules-config [% :codeowners]))) modules)]
     (concat
      (for [module  modules
            :let    [team      (modules/module-team modules-config module)
                     src-dir   (modules/module-dir modules-config module "src")
                     value     (get-in modules-config [module :codeowners])
                     declined? (contains? declined module)]
            problem (cond-> []
                      (not (boolean? value))
                      (conj {:type :unknown-value, :module module, :value value})

                      (and (not declined?) (not (contains? team->codeowner team)))
                      (conj {:type :no-codeowner, :module module, :team team})

                      (and (not declined?) (not (source? src-dir)))
                      (conj {:type :no-source, :module module, :src-dir src-dir}))]
        problem)
      (for [[team team-modules] (sort-by key (group-by #(modules/module-team modules-config %)
                                                       (remove declined modules)))
            :let                [handle (get team->codeowner team)]
            :when               (and (contains? team->codeowner team) (not (valid-codeowner? handle)))]
        {:type :bad-codeowner, :team team, :value handle, :modules (vec team-modules)})
      (uncovered-nested-problems modules-config team->codeowner source? entries)))))

(defn- pattern-covers?
  "Whether CODEOWNERS `pattern`, a directory or a `<path>.*` root-file glob from the block, matches `path`."
  [pattern path]
  (if (str/ends-with? pattern ".*")
    (let [stem (subs pattern 0 (dec (count pattern)))]
      (and (str/starts-with? path stem)
           (not (str/includes? (subs path (count stem)) "/"))))
    (path-within? pattern path)))

(defn- shadowed-lines
  "Rule lines above the generated block in `existing` whose path falls inside one of `patterns`.
  With no block, every line counts as above it.
  Paths with wildcards are compared as literal text, so they are found only when the text matches."
  [existing patterns]
  (let [above (subs existing 0 (or (str/index-of existing codeowners-begin-marker) (count existing)))]
    (for [line  (str/split-lines above)
          :let  [path (some-> (re-find #"^\s*([^#\s]\S*)" line) second (str/replace #"^/" ""))]
          :when (and path (some #(pattern-covers? % path) patterns))]
      (str/trim line))))

(defn- markers-problem
  "A `:broken-markers` problem (`:begin`, `:end`), or nil when the markers are sound.
  Sound means no marker at all, or each marker exactly once with BEGIN before END."
  [existing]
  (let [begin (str/index-of existing codeowners-begin-marker)
        end   (str/index-of existing codeowners-end-marker)]
    (when-not (or (= nil begin end)
                  (and begin
                       end
                       ;; A marker is there once when its first and last positions match.
                       (= begin (str/last-index-of existing codeowners-begin-marker))
                       (= end (str/last-index-of existing codeowners-end-marker))
                       (< begin end)))
      {:type :broken-markers, :begin begin, :end end})))

(defn- codeowners-file-problems
  "Problems with the `existing` CODEOWNERS text for the block's `entries`, as maps keyed by `:type`.
  Broken markers give a [[markers-problem]].
  Otherwise, lines above the block inside its paths give a `:shadowed-lines` problem listing them under `:lines`.
  Lines are not checked while the markers are broken, since the block's position is then unknown."
  [existing entries]
  (if-let [markers (markers-problem existing)]
    [markers]
    (when-let [shadowed (seq (shadowed-lines existing (mapcat :patterns entries)))]
      [{:type :shadowed-lines, :lines (vec shadowed)}])))

(defn- codeowners-problem-message
  "One problem from [[codeowners-config-problems]] or [[codeowners-file-problems]] as a sentence saying what to fix."
  [{:keys [module] :as problem}]
  (case (:type problem)
    :unknown-value  (format "Module %s sets :codeowners to %s. Use true or false, or leave it out."
                            module (pr-str (:value problem)))
    :uncovered-nested
    (format (str "Module %s belongs to %s, like its opted-in ancestor %s, but its code at %s is outside %s's"
                 " directories, so it has no code owner. Set :codeowners true on %s, or :codeowners false to leave"
                 " it unowned.")
            module (pr-str (:team problem)) (:ancestor problem) (:src-dir problem) (:ancestor problem) module)
    :no-codeowner   (format "Module %s sets :codeowners, but its team %s has no \"codeowner\" in %s."
                            module (pr-str (:team problem)) team-config-path)
    :bad-codeowner  (format (str "Team %s has \"codeowner\" %s in %s. Use one GitHub handle, such as"
                                 " \"@metabase/metabot\", so that %s can opt in.")
                            (pr-str (:team problem)) (pr-str (:value problem)) team-config-path
                            (str/join ", " (:modules problem)))
    :no-source      (format (str "Module %s sets :codeowners, but has no code at %s. The generator does not handle"
                                 " plugin code under modules/<plugin>/src; give that directory an owner by hand.")
                            module (:src-dir problem))
    :shadowed-lines (str "These lines in " codeowners-path " sit above the generated block but inside paths it owns,"
                         " so the block overrides them. Move them below the END marker:\n  "
                         (str/join "\n  " (:lines problem)))
    :broken-markers (str codeowners-path " has a broken generated block. It needs one BEGIN marker and one END"
                         " marker, in that order. Fix the markers by hand.")))

(defn- codeowners-stanza-lines
  "Lines for one entry: a `# module (team)` header, the team followed by `, declined` when the module declines.
  Otherwise the team is followed by `, not opted in` when the module did not opt in.
  Then one `pattern handle` line per pattern, or the bare pattern when the entry is unowned."
  [{:keys [module team handle opted-in? declined? patterns]}]
  (into [(format "# %s (%s%s)" module team (cond opted-in? ""
                                                 declined? ", declined"
                                                 :else     ", not opted in"))]
        (map #(cond-> % handle (str " " handle)))
        patterns))

(defn- codeowners-block
  "Generated block as one string, marker to marker, rendering `entries` in order."
  [entries]
  (str/join
   "\n"
   (concat
    [codeowners-begin-marker
     "#"
     "# Generated by `./bin/mage update-codeowners` from .clj-kondo/config/modules/config.edn. Do not edit by hand."
     "# The `codeowners` section at the top of that file says which modules are owned, and by whom."
     "# Each team's handle is its \"codeowner\" in .github/team.json."
     "# Exceptions inside these paths go below the END marker: lines above this block lose to it."
     "#"]
    (mapcat #(cons "" (codeowners-stanza-lines %)) entries)
    [""
     codeowners-end-marker])))

(defn- splice-codeowners
  "Replace the marked region (inclusive) in `existing` with `block`, or append `block` when no marker is there.
  Returns text ending in one newline.
  Throws on a [[markers-problem]]."
  [existing block]
  ;; Callers check the markers first, but splicing a bad file would put the block in the wrong place.
  (when-let [problem (markers-problem existing)]
    (throw (ex-info (codeowners-problem-message problem) problem)))
  (if-let [begin (str/index-of existing codeowners-begin-marker)]
    (let [end (str/index-of existing codeowners-end-marker)]
      (str (str/trimr (subs existing 0 begin))
           "\n\n" block
           (str/trimr (subs existing (+ end (count codeowners-end-marker))))
           "\n"))
    (str (str/trimr existing) "\n\n" block "\n")))

(defn- codeowners-outcome
  "What `update-codeowners` should do with the `existing` CODEOWNERS text, as a map keyed by `:status`.
  The statuses are `:problems`, `:up-to-date`, `:stale` (only with `check?`) and `:write`.
  A `:problems` outcome carries `:problems`, and a `:write` outcome carries the `:desired` text."
  [existing modules-config team->codeowner source? check?]
  (let [entries  (codeowners-entries modules-config team->codeowner)
        problems (into (vec (codeowners-config-problems modules-config team->codeowner source? entries))
                       (codeowners-file-problems existing entries))
        desired  (when (empty? problems)
                   (splice-codeowners existing (codeowners-block entries)))]
    (cond
      (seq problems)       {:status :problems, :problems problems}
      (= existing desired) {:status :up-to-date}
      check?               {:status :stale}
      :else                {:status :write, :desired desired})))

(defn cli-update-codeowners
  "Regenerate the module-ownership block in `.github/CODEOWNERS`.
  With `--check`, exit non-zero when the file is stale instead of writing it.
  Exits non-zero, printing each problem, when [[codeowners-outcome]] finds any."
  [cli-args]
  (let [outcome (codeowners-outcome (slurp codeowners-path)
                                    (read-modules-config)
                                    (read-team->codeowner)
                                    has-source?
                                    (get-in cli-args [:options :check]))]
    (case (:status outcome)
      :problems
      (do (doseq [problem (:problems outcome)]
            (println (c/red (codeowners-problem-message problem))))
          (u/exit 1))

      :up-to-date
      (do (println (c/green "CODEOWNERS module ownership is up to date."))
          (u/exit 0))

      :stale
      (do (println (c/red "CODEOWNERS module ownership is out of date. Run ./bin/mage update-codeowners."))
          (u/exit 1))

      :write
      (do (spit codeowners-path (:desired outcome))
          (println (c/green (str "Updated " codeowners-path ".")))
          (u/exit 0)))))

;;;; =============================================================================
;;;; Module tree
;;;; =============================================================================

(defn- module-display-tree
  "Build the nested map consumed by [[tree-node-lines]].

  Grouping nodes that are not modules omit `:module`."
  [modules-config]
  (reduce (fn [tree module]
            (update-in tree
                       (into []
                             (mapcat (fn [segment] [:children segment]))
                             (module-explorer/module->tree-path modules-config module))
                       assoc :module module))
          {}
          (keys modules-config)))

(defn- sorted-children
  "Sort child nodes alphabetically, with enterprise nodes last."
  [node]
  (sort-by (fn [[segment _]] [(if (or (= segment "enterprise")
                                      (str/starts-with? segment "enterprise/"))
                                1
                                0)
                              segment])
           (:children node)))

(defn- tree-node-lines
  "Render a tree node and its descendants.

  Dashes show depth. Grouping nodes are dimmed. Modules with a custom prefix
  show `*`, or the prefix itself when `show-prefixes?` is true."
  [modules-config show-prefixes? path node]
  (let [depth   (dec (count path))
        module  (:module node)
        display (str/join "." path)
        line    (str (when (pos? depth)
                       (str (apply str (repeat depth "-")) " "))
                     (if module display (c/dark display))
                     (when-let [prefix (and module (module-explorer/explicit-ns-prefix modules-config module))]
                       (if show-prefixes?
                         (str " " (c/yellow (str "(" prefix ")")))
                         (str " " (c/yellow "*")))))]
    (into [line]
          (mapcat (fn [[segment child]]
                    (tree-node-lines modules-config show-prefixes? (conj path segment) child)))
          (sorted-children node))))

(defn- write-explorer!
  "Write the HTML explorer, or with `:json` the data it shows, to `output` or to stdout, and exit."
  [modules-config {:keys [output no-stats json]}]
  (let [data (module-explorer/explorer-data modules-config {:stats? (not no-stats), :resolve-any? true})
        text (if json (json/generate-string data) (module-explorer/page data))]
    (if output
      (do (spit output text)
          (println (c/green (str "Wrote " output))))
      (do (print text)
          ;; u/exit throws for bb to catch, which skips the flush at shutdown
          (flush)))
    (u/exit 0)))

(defn cli-print-module-tree
  "Print the module tree, nesting enterprise extensions under their OSS module.

  Marks modules whose namespace prefix differs from their name.
  With `--html`, writes the interactive explorer instead, and with `--json` the data it shows.
  Exits with an error when given both, or given `--output` or `--no-stats` without either."
  [{:keys [options] :as _parsed}]
  (let [{:keys [html json output no-stats]} options]
    (cond
      (and html json)      (u/exit "Give only one of --html, --json." 1)
      (or html json)       (write-explorer! (read-modules-config) options)
      (or output no-stats) (u/exit "Give --output and --no-stats only with --html or --json." 1)))
  (let [modules-config (read-modules-config)
        tree           (module-display-tree modules-config)
        roots          (cond->> (sorted-children tree)
                         (:nested-only options) (filter (fn [[_ node]] (seq (:children node)))))
        starred        (count (keep #(module-explorer/explicit-ns-prefix modules-config %) (keys modules-config)))]
    (doseq [[segment node] roots
            line            (tree-node-lines modules-config (:prefixes options) [segment] node)]
      (println line))
    (println)
    (println (c/dark (str (count modules-config) " modules, "
                          (count (filter #(= (namespace %) "enterprise") (keys modules-config)))
                          " enterprise"
                          (when (pos? starred)
                            (str ", " starred " custom prefixes ("
                                 (if (:prefixes options) "shown in parentheses" "marked with *")
                                 ")")))))
    (u/exit 0)))

(defn cli-can-skip-driver-tests
  "Exits with zero status code if we can skip driver tests, nonzero if we cannot.

  Invoke this from the CLI with

    ./bin/mage can-skip-driver-tests [git-ref]"
  [[git-ref, :as _arguments]]
  (let [deps          (dependencies)
        updated-files (u/updated-files (or git-ref "master"))
        updated       (updated-files->updated-modules updated-files)
        needed?       (driver-tests-needed? deps updated-files updated)]
    ;; Not strictly necessary, but people looking at CI will appreciate having this extra info.
    (print-updated-and-unaffected-modules deps updated needed?)
    (u/exit (if needed? 1 0))))

;;;; =============================================================================
;;;; Fix modules config
;;;; =============================================================================
(defn cli-fix-config
  "Regenerate `.clj-kondo/config/modules/config.edn` so it passes `metabase.core.modules-test`.

  Fast path: evaluate in the running dev nREPL (a few seconds). Fallback: spawn a cold JVM (~25s) when no
  dev REPL is running."
  [{:keys [options] :as _parsed}]
  (let [port  (some-> (:port options) str str/trim parse-long)
        timer (u/start-timer)
        exit  (be-dev/eval-or-spawn
               {:port       port
                :nrepl-ns   "dev.modules-config"
                :nrepl-code "(update-config!)"
                :jvm-args   ["-X:dev" "dev.modules-config/fix-config!"]
                :nrepl-msg  (c/green "Regenerating modules config via the running dev REPL...")
                :jvm-msg    (c/yellow "No dev REPL found — starting a JVM (slower; start your dev REPL for ~5s runs)...")})]
    ;; Reported here because a change to the module graph is what leaves an exemption unreached.
    (doseq [module (unreached-driver-test-exemptions (dependencies) driver-test-rules)]
      (println (format "WARNING: no driver-test trigger depends on %s -- remove it from driver-test-exemptions in mage.modules"
                       module)))
    (printf "\nFinished in %.1fs\n" (/ (u/since-ms timer) 1000.0))
    (flush)
    (u/exit (or exit 0))))

;;;; =============================================================================
;;;; Driver test decisions - consolidated logic for which drivers to run
;;;; =============================================================================

(def cloud-drivers
  "Drivers that run on cloud infrastructure and require secrets. These are more expensive to run,
  since they need round trip times, so we skip them on PRs unless specifically needed."
  #{:athena :bigquery :databricks :motherduck :redshift :snowflake})

(def ^:private all-drivers
  "All driver test jobs in drivers.yml, in order."
  [:h2
   :athena
   :bigquery
   :clickhouse
   :databricks
   :druid-jdbc
   :mongo
   :mongo-ssl
   :mongo-sharded-cluster
   :motherduck
   :mysql-mariadb
   :oracle
   :postgres
   :presto-jdbc
   :redshift
   :snowflake
   :sparksql
   :sqlite
   :sqlserver
   :starburst
   :vertica])

(def ^:private driver-directory->drivers
  "Maps driver directory names to the driver keyword(s) they correspond to.
   Most directories map to a single driver, but some (like mongo) map to multiple test jobs."
  {"athena" [:athena]
   "bigquery-cloud-sdk" [:bigquery]
   "clickhouse" [:clickhouse]
   "databricks" [:databricks]
   "druid-jdbc" [:druid-jdbc]
   "mongo" [:mongo :mongo-ssl :mongo-sharded-cluster]
   "motherduck" [:motherduck]
   "oracle" [:oracle]
   "presto-jdbc" [:presto-jdbc]
   "redshift" [:redshift]
   "snowflake" [:snowflake]
   "sparksql" [:sparksql]
   "sqlserver" [:sqlserver]
   "starburst" [:starburst]
   "vertica" [:vertica]})

(def ^:private multi-version-drivers
  "Drivers with multiple DB versions in drivers.yml where older versions only run on master/release,
   driver/SQL/deps changes, or explicit force-run labels."
  #{:mongo :mysql-mariadb :oracle :postgres})

(def ^:private builtin-driver-path-patterns
  "Maps built-in driver keywords to path patterns matching their driver source, tests, and test-data files."
  {:h2            [#"^(?:src|test)/metabase/driver/h2(?:/|\.clj$|_test\.clj$)"
                   #"^test/metabase/test/data/h2\.clj$"]
   :mysql-mariadb [#"^(?:src|test)/metabase/driver/mysql(?:/|\.clj$|_test\.clj$)"
                   #"^test/metabase/test/data/mysql\.clj$"]
   :postgres      [#"^(?:src|test)/metabase/driver/postgres(?:/|\.clj$|_test\.clj$)"
                   #"^test/metabase/test/data/postgres\.clj$"]
   :sqlite        [#"^(?:src|test)/metabase/driver/sqlite(?:/|\.clj$|_test\.clj$)"
                   #"^test/metabase/test/data/sqlite\.clj$"]})

(defn- drivers-with-file-changes
  "Returns a set of driver keywords that have file changes in modules/drivers/<driver>/ or built-in driver paths."
  [updated-files]
  (into #{}
        (mapcat (fn [filename]
                  (or (when-let [[_ dir-name] (re-matches #"modules/drivers/([^/]+)/.*" filename)]
                        (get driver-directory->drivers dir-name))
                      (for [[driver patterns] builtin-driver-path-patterns
                            :when (some #(re-find % filename) patterns)]
                        driver))))
        updated-files))

(defn- all-versions-file-changed?
  "True when `updated-files` touches shared driver dependency or SQL/JDBC base files that could affect older DB versions."
  [updated-files]
  (boolean
   (some (fn [filename]
           (or (= filename "deps.edn")
               (= filename "modules/drivers/deps.edn")
               (= filename "modules/drivers/hive-like/deps.edn")
               (= filename "modules/embedder/deps.edn")
               (boolean (re-find #"^src/metabase/driver/sql(?:_jdbc)?(?:/|\.clj$)" filename))))
         updated-files)))

(defn- parse-bool
  "Parse a string boolean from CLI args. Returns true for 'true', false otherwise."
  [s]
  (= (str/lower-case (str s)) "true"))

(defn- parse-only-driver
  "Parse the `--only-driver` CLI arg into a driver keyword, or nil when unset.

  Throws on an unknown driver: a typo would otherwise read as `nil` and quietly run the normal decisions
  instead of the one job that was asked for."
  [s]
  (when-not (str/blank? s)
    (let [driver (keyword (str/trim s))]
      (when-not (contains? (set all-drivers) driver)
        (throw (ex-info (str "Unknown driver: " (str/trim s))
                        {:driver driver, :known-drivers (mapv name all-drivers)})))
      driver)))

(defn- parse-labels
  "Parse comma-separated labels string into a set of label strings."
  [labels-str]
  (if (str/blank? labels-str)
    #{}
    (into #{} (map str/trim) (str/split labels-str #","))))

(defn run-driver-label
  "PR label string that opts `driver`'s test job into a given CI run."
  [driver]
  (str "ci:run-" (name driver)))

(defn- driver-decision
  "Determine if a driver should run and why.

   Returns a map with :should-run (boolean) and :reason (string).

   For the decision priority order, see: mage -driver-decisions -h

   ## What counts as 'driver deps affected'?

   The driver module is considered affected when:
   - Files in modules/drivers/* are changed (triggers all drivers)
   - deps.edn is changed (triggers all drivers)
   - A module that a driver-test trigger depends on is changed, unless [[driver-exempt?]] exempts it"
  [driver
   {:keys [force-run pr-labels skip particular-driver-changed? only-driver]}
   driver-deps-affected?
   updated]
  (cond
    ;; Priority 0: a request for one named driver job (workflow_dispatch on drivers.yml). Runs exactly
    ;; that driver and nothing else -- not even H2/Postgres, since asking for a job by name is a
    ;; stronger signal than any rule below.
    only-driver
    (if (= driver only-driver)
      {:should-run true
       :reason     (str "requested via --only-driver=" (name only-driver))}
      {:should-run false
       :reason     (str "--only-driver=" (name only-driver) " requested instead")})

    ;; Priority 1: Global force-run. Every driver runs.
    force-run
    {:should-run true
     :reason "force-run (master/release branch or ci:run-all label)"}

    ;; Priority 2: Global skip (no backend changes)
    skip
    {:should-run false
     :reason "workflow skip (no backend changes)"}

    ;; Priority 3: H2 and Postgres always run when backend tests run
    (#{:h2 :postgres} driver)
    {:should-run true
     :reason "H2/Postgres always run"}

    ;; Priority 4: ci:run-all-drivers or ci:run-<driver> label
    (or (contains? pr-labels "ci:run-all-drivers")
        (contains? pr-labels (run-driver-label driver)))
    {:should-run true
     :reason (if (contains? pr-labels "ci:run-all-drivers")
               "ci:run-all-drivers label"
               (str (run-driver-label driver) " label"))}

    ;; Priority 5: The driver's own source changed - the change is exactly what needs testing.
    (contains? particular-driver-changed? driver)
    {:should-run true
     :reason "driver files changed"}

    ;; Priority 6: Cloud driver + ci:run-all-cloud-drivers label
    (and (contains? cloud-drivers driver)
         (contains? pr-labels "ci:run-all-cloud-drivers"))
    {:should-run true
     :reason "ci:run-all-cloud-drivers label"}

    ;; Priority 7: Cloud driver + module triggering cloud dbs updated → run it
    (and (contains? cloud-drivers driver)
         (seq (set/intersection updated modules-triggering-cloud-drivers)))
    {:should-run true
     :reason "Module updated which explicitly triggers cloud drivers"}

    ;; Priority 8: Cloud driver + driver deps affected (e.g., deps.edn changed)
    (and (contains? cloud-drivers driver)
         driver-deps-affected?)
    {:should-run true
     :reason "driver module affected by shared code changes"}

    ;; Priority 9: Cloud driver, no relevant changes → skip
    (contains? cloud-drivers driver)
    {:should-run false
     :reason "no relevant changes for cloud driver"}

    ;; Priority 10: Driver deps affected by shared code changes
    driver-deps-affected?
    {:should-run true
     :reason "driver module affected by shared code changes"}

    ;; Priority 11: Self-hosted driver, not affected
    :else
    {:should-run false
     :reason "driver module not affected"}))

(defn- change-analysis
  "What [[driver-decision]] needs to know about a change to `updated-files`, whose modules are `updated`.
  Returns a map of `:updated`, `:driver-affected?`, `:important-file-changed?`, `:particular-driver-changed?`,
  and `:all-versions-file-changed?`."
  [deps updated-files updated]
  {:updated                    (into (sorted-set) updated)
   :driver-affected?           (driver-deps-affected? deps updated)
   :important-file-changed?    (boolean (changes-important-file-for-drivers? updated-files))
   :particular-driver-changed? (drivers-with-file-changes updated-files)
   :all-versions-file-changed? (all-versions-file-changed? updated-files)})

(defn- run-all-versions?
  "Whether `driver` should run all configured DB versions (including older compatibility versions) rather than latest only."
  [driver
   {:keys [force-run pr-labels only-driver particular-driver-changed? all-versions-file-changed?]}
   should-run]
  (boolean
   (and should-run
        (or force-run
            (= driver only-driver)
            (contains? pr-labels "ci:run-all-drivers")
            (contains? pr-labels (run-driver-label driver))
            (contains? particular-driver-changed? driver)
            all-versions-file-changed?))))

(defn- driver-decisions
  "One [[driver-decision]] per driver in [[all-drivers]], each with its `:driver` and `:run-all-versions`.
  Takes the `ctx` of [[driver-decision]] without `:particular-driver-changed?`, and a [[change-analysis]] or nil."
  [ctx {:keys [updated driver-affected? important-file-changed? particular-driver-changed? all-versions-file-changed?]}]
  (let [ctx (assoc ctx
                   :particular-driver-changed? (or particular-driver-changed? #{})
                   :all-versions-file-changed? (boolean all-versions-file-changed?))]
    (mapv (fn [driver]
            (let [decision (driver-decision driver
                                            ctx
                                            ;; module dependency check combines both conditions
                                            (boolean (or driver-affected? important-file-changed?))
                                            (or updated #{}))]
              (assoc decision
                     :driver driver
                     :run-all-versions (run-all-versions? driver ctx (:should-run decision)))))
          all-drivers)))

(defn driver-tests-needed?
  "Whether `-driver-decisions` runs any driver beyond H2 and Postgres for a change to `updated-files`.
  The `updated` modules are the ones those files belong to.
  PR labels are not considered."
  [deps updated-files updated]
  (boolean
   (some (fn [{:keys [driver should-run]}]
           (and should-run (not (#{:h2 :postgres} driver))))
         (driver-decisions {:pr-labels #{}} (change-analysis deps updated-files updated)))))

(defn- cli-driver-decisions
  "Determine which driver tests should run based on PR context.

   Outputs decisions in GITHUB_OUTPUT format (key=value lines) plus human-readable logs.
   Use --github-output-only to output only the key=value lines for CI.

   Usage:
     ./bin/mage -driver-decisions \\
       --git-ref=master \\
       --force-run=false \\
       --pr-labels=ci:run-all-cloud-drivers,other-label \\
       --skip=false \\
       --only-driver=bigquery"
  [{:keys [options] :as _parsed}]
  (let [github-output-only? (some? (:github-output-only options))
        git-ref (get options :git-ref "master")
        force-run (parse-bool (:force-run options))
        only-driver (parse-only-driver (:only-driver options))
        ;; force-run and --only-driver each decide every driver on their own, so the change
        ;; analysis is not consulted there.
        analysis (when-not (or force-run only-driver)
                   (let [updated-files (u/updated-files git-ref)]
                     (change-analysis (dependencies) updated-files (updated-files->updated-modules updated-files))))
        {:keys [particular-driver-changed? updated driver-affected? important-file-changed?]} analysis
        ctx {:git-ref git-ref
             :force-run force-run
             :pr-labels (parse-labels (:pr-labels options))
             :skip (parse-bool (:skip options))
             :only-driver only-driver}
        decisions (driver-decisions ctx analysis)]
    (if github-output-only?
      ;; In github-output-only mode, print just the key=value lines (no colors)
      (doseq [{:keys [driver should-run run-all-versions]} decisions]
        (println (str (name driver) "-should-run=" should-run))
        (when (contains? multi-version-drivers driver)
          (println (str (name driver) "-run-all-versions=" run-all-versions))))
      (do
        ;; Print module analysis summary
        (when analysis
          (println "")
          (println "=== Module Analysis ===")
          (println "Changed modules:" (pr-str updated))
          (println "Driver module affected:" driver-affected?)
          (println "Important file changed:" important-file-changed?)
          (println "Drivers with file changes:" (pr-str particular-driver-changed?)))
        (println "")
        ;; Print human-readable decision summary
        (println "=== Driver Decisions ===")
        (doseq [{:keys [driver should-run run-all-versions reason]} decisions]
          (println (format "%-25s %s%s - %s"
                           (name driver)
                           (if should-run (c/green "RUN ") (c/yellow "SKIP"))
                           (if (and should-run (contains? multi-version-drivers driver))
                             (if run-all-versions " [all versions]" " [latest only]")
                             "")
                           reason)))
        (println "")
        ;; Print GITHUB_OUTPUT preview with colors
        (let [{drivers-to-run true drivers-to-skip false} (group-by :should-run decisions)]
          (println (c/green (str "\n=== Drivers to Run (" (count drivers-to-run) ") ===")))
          (doseq [{:keys [driver run-all-versions]} drivers-to-run]
            (println (str (name driver) "-should-run=true"))
            (when (contains? multi-version-drivers driver)
              (println (str (name driver) "-run-all-versions=" run-all-versions))))
          (println (c/yellow (str "\n=== Drivers to Skip (" (count drivers-to-skip) ") ===")))
          (doseq [{:keys [driver]} drivers-to-skip]
            (println (str (name driver) "-should-run=false"))
            (when (contains? multi-version-drivers driver)
              (println (str (name driver) "-run-all-versions=false")))))))
    (u/exit 0)))

(defn -main
  "See [[cli-driver-decisions]]."
  [{:keys [options] :as parsed}]
  (binding [*github-output-only?* (:github-output-only options)]
    (cli-driver-decisions parsed)))
