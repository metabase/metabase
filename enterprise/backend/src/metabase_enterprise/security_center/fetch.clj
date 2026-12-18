(ns metabase-enterprise.security-center.fetch
  "Fetch security advisories from the MetaStore and upsert into the appdb."
  (:require
   [clj-http.client :as http]
   [java-time.api :as t]
   [metabase-enterprise.security-center.db :as security-center.db]
   [metabase-enterprise.security-center.matching :as matching]
   [metabase-enterprise.security-center.models.security-advisory :as security-advisory]
   [metabase.config.core :as config]
   [metabase.premium-features.core :as premium-features]
   [metabase.security-center.schema :as security-center.schema]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

;;; ---------------------------------------- Store API response schemas ----------------------------------------

(mr/def ::severity
  [:enum "critical" "high" "medium" "low"])

(mr/def ::affected-version
  [:map
   [:min ::security-center.schema/semver]
   [:fixed ::security-center.schema/semver]])

(mr/def ::driver
  [:enum :default :postgres :mysql :h2])

(mr/def ::matching-query
  "A map of driver -> honeysql query stored as EDN string."
  [:map-of ::driver :string])

(mr/def ::versioned-matching-query
  "A matching query for a matching-engine version. The query is checked only for versions this instance runs, since a
  newer engine may take queries of another shape. A null query affects every instance, as a null `matching_query` does."
  [:map
   [:engine_version [:int {:min 1}]]
   [:query [:maybe :any]]])

(mr/def ::advisory
  [:map
   [:id ::security-center.schema/advisory-id]
   [:title [:string {:min 1}]]
   [:severity ::severity]
   [:description [:string {:min 1}]]
   [:published_at ms/TemporalString]
   [:updated_at ms/TemporalString]
   [:advisory_url [:maybe :string]]
   [:affected_versions [:vector {:min 1} ::affected-version]]
   [:download_jar_urls {:optional true} [:maybe ::security-center.schema/download-jar-urls]]
   [:matching_query [:maybe ::matching-query]]
   [:matching_queries {:optional true} [:maybe [:sequential ::versioned-matching-query]]]
   [:remediation [:string {:min 1}]]])

;;; ---------------------------------------- Fetch helpers ----------------------------------------

(def ^:private ^String hm-url
  "Base URL for the Harbormaster / MetaStore API."
  premium-features/token-check-url)

(defn- advisories-url [token base-url]
  (format "%s/api/%s/v2/security-advisories" base-url token))

(defn- latest-updated-at
  "Return the maximum `updated_at` across all advisories as an ISO-8601 string, or nil if none exist."
  []
  (some-> (security-center.db/max-advisory-updated-at)
          t/instant
          t/format))

(defn- parse-matching-queries
  "The advisory's `matching_queries` entries, `[]` when it has none, with the query of each entry this instance can
  run read and checked as `matching_query` is. The queries of newer engine versions are kept as their EDN strings,
  unchecked."
  [matching-queries]
  (mapv (fn [{:keys [engine_version query] :as entry}]
          (if (<= engine_version matching/engine-version)
            (assoc entry :query (matching/parse-matching-query
                                 (mu/validate-throw [:maybe ::matching-query] query)))
            entry))
        matching-queries))

(defn- parse-advisory
  "Parse matching query EDN strings, convert temporal strings, and rename :id to :advisory_id."
  [advisory]
  {:advisory_id       (:id advisory)
   :title             (:title advisory)
   :severity          (:severity advisory)
   :description       (:description advisory)
   :advisory_url      (:advisory_url advisory)
   :remediation       (:remediation advisory)
   :affected_versions (:affected_versions advisory)
   :download_jar_urls (:download_jar_urls advisory)
   :matching_query    (matching/parse-matching-query (:matching_query advisory))
   :matching_queries  (parse-matching-queries (:matching_queries advisory))
   :published_at      (t/offset-date-time (:published_at advisory))
   :updated_at        (t/offset-date-time (:updated_at advisory))})

(mu/defn ^:private fetch-advisories-from-store :- [:maybe [:sequential [:map]]]
  "GET advisories from the MetaStore. Returns a seq of advisory maps, or nil when there is no token.
   Throws when the MetaStore responds with a non-2xx status.
   Sends `since`, when given, as a cursor so only advisories changed after it are returned."
  [since :- [:maybe :string]]
  (when-let [token (premium-features/premium-embedding-token)]
    (let [site-uuid    (premium-features/site-uuid-for-premium-features-token-checks)
          url          (advisories-url token hm-url)
          query-params (cond-> {:site-uuid  site-uuid
                                :mb-version (:tag config/mb-version-info)}
                         since (assoc :since (str since)))
          resp         (http/get url
                                 {:query-params       query-params
                                  :throw-exceptions   false
                                  :socket-timeout     5000
                                  :connection-timeout 2000})]
      (if (http/success? resp)
        (let [advisories (:advisories (json/decode+kw (:body resp)))]
          (mu/validate-throw [:sequential ::advisory] advisories)
          (mapv parse-advisory advisories))
        (throw (ex-info (format "Advisory fetch failed with status %s" (:status resp))
                        {:status (:status resp)}))))))

(defn sync-advisories!
  "Fetch advisories from the MetaStore and upsert into the appdb.
   Throws if the fetch fails or any advisory fails to upsert. While some row has `matching_queries` NULL (stored by a
   build that dropped the entries), fetches every advisory, then sets the rows still NULL to no entries."
  []
  (let [full?      (security-center.db/any-advisory-without-matching-queries?)
        advisories (fetch-advisories-from-store (when-not full? (latest-updated-at)))]
    (if (seq advisories)
      (let [total    (count advisories)
            failures (reduce (fn [n advisory]
                               (try
                                 (security-advisory/upsert-advisory! advisory)
                                 n
                                 (catch Exception e
                                   (log/errorf e "Error upserting advisory %s" (:advisory_id advisory))
                                   (inc n))))
                             0
                             advisories)
            synced   (- total failures)]
        (log/infof "Synced %d/%d advisories from MetaStore" synced total)
        (when (pos? failures)
          (throw (ex-info (format "Failed to upsert %d/%d advisories" failures total)
                          {:failures failures :total total}))))
      (log/info "No new advisories from MetaStore"))
    (when (and full? (some? advisories))
      (security-advisory/clear-null-matching-queries!))))
