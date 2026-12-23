(ns metabase-enterprise.security-center.version
  "Version checks of advisories, and the match status an advisory reads as for the running version."
  (:require
   [clojure.string :as str]
   [metabase.config.core :as config]
   [metabase.security-center.schema :as schema]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr])
  (:import
   (org.semver4j Semver)))

(set! *warn-on-reflection* true)

(mu/defn parse-version :- [:maybe [:fn #(instance? Semver %)]]
  "Parse a version string like \"v1.55.3\" or \"1.63.21.1\" into a Semver instance.
   Drops the leading 0/1 edition, and pads a missing patch segment.
   Returns nil on failure."
  [version-string :- [:maybe :string]]
  (when-let [[_ version] (some->> version-string (re-matches #"^v?[01]\.(.*)$"))]
    (try
      (Semver/coerce (str/replace version #"^(\d+\.\d+)([^.]*)$" "$1.0$2"))
      (catch Exception _
        nil))))

(defn instance-version
  "The parsed version of the running Metabase, or nil when its tag does not parse."
  []
  (parse-version (:tag config/mb-version-info)))

(defn- version-in-range?
  "True if `version` is >= min and < fixed. A nil `version` (e.g. vLOCAL_DEV or
   vUNKNOWN, which don't parse) is treated as not in any range."
  [version {:keys [min fixed]}]
  (when version
    (let [^Semver min-v   (parse-version min)
          ^Semver fixed-v (parse-version fixed)]
      (and min-v fixed-v
           (.isGreaterThanOrEqualTo ^Semver version min-v)
           (.isLowerThan ^Semver version fixed-v)))))

(defn affected-by-version?
  "True if `version` falls in any of the affected version ranges."
  [version ranges]
  (boolean (some #(version-in-range? version %) ranges)))

(def impacting-statuses
  "The match statuses of an advisory that impacts the instance."
  #{:active :error})

(mu/defn effective-match-status :- ::schema/match-status
  "The stored match status of `advisory` as it reads for `version`. Out of range, `:active` reads as `:resolved` and
  `:error` or `:unknown` as `:not_affected`; a nil `version` keeps the stored status."
  [{:keys [match_status affected_versions]} :- [:map {::mr/deliberately-open true}
                                                [:match_status ::schema/match-status]
                                                [:affected_versions ::schema/affected-versions]]
   version :- [:maybe [:fn #(instance? Semver %)]]]
  (if (or (nil? version) (affected-by-version? version affected_versions))
    match_status
    (case match_status
      :active             :resolved
      (:error :unknown)   :not_affected
      match_status)))

(defn effective-match-status-or-stored
  "[[effective-match-status]], or the stored match status when `advisory`'s affected versions are malformed."
  [advisory version]
  (try
    (effective-match-status advisory version)
    (catch Exception e
      (log/warnf e "Cannot check advisory %s against the running version" (:advisory_id advisory))
      (:match_status advisory))))

(defn- effective-match-statuses-xf
  "Transducer replacing each advisory's `:match_status` with [[effective-match-status-or-stored]] for the running
  version."
  []
  (let [version (instance-version)]
    (map #(assoc % :match_status (effective-match-status-or-stored % version)))))

(defn impacting-advisories-xf
  "Transducer keeping the advisories whose effective match status for the running version is one of
  [[impacting-statuses]], with that status."
  []
  (comp (effective-match-statuses-xf) (filter (comp impacting-statuses :match_status))))

(defn assoc-effective-match-statuses
  "`advisories` with each `:match_status` replaced by [[effective-match-status]] for the running version."
  [advisories]
  (into [] (effective-match-statuses-xf) advisories))

(defn impacting-advisories
  "Those of `advisories` whose effective match status for the running version is one of [[impacting-statuses]], with
  that status."
  [advisories]
  (into [] (impacting-advisories-xf) advisories))
