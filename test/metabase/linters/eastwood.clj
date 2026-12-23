(ns metabase.linters.eastwood
  (:require
   [clojure.java.io :as io]
   [clojure.tools.namespace.find :as ns.find]
   [eastwood.lint :as eastwood]
   [metabase.linters.common :as common])
  (:import (java.io File)))

(set! *warn-on-reflection* true)

(def ^:private ignored-faults
  "Linters to skip in a whole namespace, for findings that are deliberate.
  Eastwood can also match a line, but those entries break whenever an unrelated edit moves the code."
  '{:deprecations
    {;; every `Liquibase.update` overload that writes SQL to a `Writer` is deprecated; the replacement is the
     ;; command API
     metabase.app-db.liquibase      true
     ;; `(URL. s)`: `URI` parses differently, and these check URLs that will then be fetched with `URL`'s own parsing
     metabase.driver.mysql          true
     metabase.driver.sqlite         true
     metabase.llm.provider.settings true
     metabase.llm.settings          true
     metabase.server.middleware.ssl true
     metabase.util.http             true
     ;; specmonstah has no replacement for `spec-gen-assoc-relations`
     metabase.test.generate         true}

    :unused-ret-vals-in-try
    {;; `reduce-kv` run for its side effects, chosen for speed
     metabase.util.log true}

    :unused-ret-vals
    {;; a spy that calls the real function for its side effect
     metabase-enterprise.search.semantic.migration-test true
     ;; `Class/forName` to load the JDBC driver class
     metabase.driver.presto-jdbc-test                   true
     ;; `reduce-kv` run for its side effects (validating query map keys), chosen for perf
     metabase.funnysql.format                           true}

    ;; `(is true)` in branches that skip a test, or that follow a call whose only check is that it didn't throw
    :suspicious-test
    {metabase-enterprise.search.entity-retrieval.appdb-mode-test  true
     metabase-enterprise.search.semantic.appdb-pgvector-mode-test true
     metabase.driver.clickhouse-impersonation-test                true
     metabase.driver.mongo-test                                   true}

    :constant-test
    {metabase-enterprise.search.entity-retrieval.appdb-mode-test  true
     metabase-enterprise.search.semantic.appdb-pgvector-mode-test true
     metabase.driver.clickhouse-impersonation-test                true
     metabase.driver.mongo-test                                   true
     ;; macro tests over literal arguments
     metabase.util-test                                           true
     metabase.util.match-test                                     true}

    :def-in-def
    {;; these tests check `defsetting` itself
     metabase.settings.models.setting-test true}
    ;; this test checks `defsetting` in another namespace
    :wrong-ns-form {metabase.settings.models.setting-test true}})

(def ^:private default-options
  {:config-files   ["test_resources/eastwood_config.clj"]
   :ignored-faults ignored-faults})

(defn- driver-source-path?
  "Whether `f` is a driver's `modules/drivers/<driver>/src` directory."
  [^File f]
  (let [drivers-dir (some-> f .getParentFile .getParentFile)]
    (and (= "src" (.getName f))
         (= "drivers" (some-> drivers-dir .getName))
         (= "modules" (some-> drivers-dir .getParentFile .getName)))))

(defn- relative-path
  "`f` relative to the working directory. `:drivers` puts each driver's `src` on the classpath as an absolute path,
  and the weekly report links each finding by its file path."
  [^File f]
  (let [cwd (.toAbsolutePath (.toPath (File. "")))]
    (str (.relativize cwd (.toAbsolutePath (.toPath f))))))

(defn- partition-namespaces
  "When `:partition/total` and `:partition/index` are set, deterministically select that strided slice of all
  namespaces under `source-paths` so Eastwood can run across multiple CI shards without dropping namespaces."
  [source-paths {:partition/keys [total index] :as options}]
  (let [clean-opts (dissoc options :partition/total :partition/index)]
    (if (and (pos-int? total) (> total 1) (nat-int? index) (< index total))
      (let [all-nses (->> source-paths
                          (mapcat #(ns.find/find-namespaces-in-dir (io/file %) ns.find/clj))
                          distinct
                          (sort-by str)
                          vec)
            selected (into [] (keep-indexed (fn [i ns-sym] (when (= index (mod i total)) ns-sym))) all-nses)]
        (assoc clean-opts :namespaces selected))
      clean-opts)))

(defn eastwood
  "Entry-point for the :eastwood alias. Lints `src`, `enterprise/backend/src` and every driver's `src` directory on
  the classpath, which `:drivers` puts there, so a new driver is linted without listing it in deps.edn."
  [options]
  (let [source-paths (into ["src" "enterprise/backend/src"]
                           (comp (filter driver-source-path?)
                                 (map relative-path))
                           (sort (common/source-paths)))]
    (eastwood/eastwood-from-cmdline
     (merge
      default-options
      {:source-paths source-paths}
      (partition-namespaces source-paths options)))))

(defn eastwood-tests
  "Entry-point for the :eastwood/test alias. Derives :source-paths from classpath directories
  whose basename is `test` so we don't have to hardcode the per-driver test paths in deps.edn —
  they're already on the classpath via :drivers-dev's :extra-paths. Excludes `.clj-kondo/test`,
  which is for clj-kondo hook tests and uses a different toolchain."
  [options]
  (eastwood/eastwood-from-cmdline
   (merge
    default-options
    {:source-paths (filterv (fn [^File f]
                              (and (= "test" (.getName f))
                                   (not= ".clj-kondo" (some-> (.getParentFile f) .getName))))
                            (common/source-paths))}
    options)))
