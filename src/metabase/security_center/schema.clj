(ns metabase.security-center.schema
  "Malli schemas for the Security Center module."
  (:require
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::advisory-id
  [:string {:min 1}])

(mr/def ::semver
  [:re #"^\d+(?:\.\d+)*$"])

(def severities
  "Every severity of an advisory or a health check, highest first."
  [:critical :high :medium :low])

(mr/def ::severity
  (into [:enum] severities))

(mr/def ::match-status
  [:enum :unknown :active :resolved :not_affected :error])

(mr/def ::version-range
  "A single affected version range with inclusive min and exclusive fixed, whose keys are the MetaStore's."
  [:map {:closed false, :description "MetaStore affected version range"}
   [:min   ::semver]
   [:fixed ::semver]])

(mr/def ::affected-versions
  [:sequential ::version-range])

(mr/def ::download-jar-url
  "A downloadable JAR for a given fixed version, whose keys are the MetaStore's."
  [:map {:closed false, :description "MetaStore downloadable JAR"}
   [:version ::semver]
   [:url     :string]])

(mr/def ::download-jar-urls
  [:sequential ::download-jar-url])

(mr/def ::driver
  "The app DB an advisory's `:matching_query` is written for. `:default` is the fallback used when there is no query
  for the app DB in use."
  [:enum :default :h2 :mysql :postgres])

(mr/def ::matching-query
  "HoneySQL query keyed by dialect, compiled with the Honey SQL library rather than Funny SQL. nil means affects all
  instances. Stored as EDN to preserve keywords that HoneySQL requires for identifiers/operators."
  [:maybe [:map {:closed true}
           [:default  {:optional true} :map]
           [:h2       {:optional true} :map]
           [:mysql    {:optional true} :map]
           [:postgres {:optional true} :map]]])

(mr/def ::security-advisory.matching-query
  "The `:matching_query` column of a SecurityAdvisory, decoded."
  ::matching-query)

(mr/def ::security-advisory.matching-queries
  "The `:matching_queries` column of a SecurityAdvisory, decoded: the advisory's matching queries, each with the
  matching-engine version it needs, keyed by driver. A query for a version newer than the code that fetched it is
  stored unchecked."
  [:maybe [:sequential [:map
                        [:engine_version :int]
                        [:query [:maybe :map]]]]])

(mr/def ::notification-deliveries
  "The `:notification_deliveries` column of a SecurityAdvisory, decoded: per channel whose last notification failed,
  the fingerprint of the channel settings it was sent with."
  [:map-of [:enum :email :slack] :string])

(def ^:private properties
  "The schema of each property of a SecurityAdvisory."
  {:advisory_id             :string
   :severity                [:or :keyword :string]
   :title                   :string
   :description             :string
   :advisory_url            :string
   :remediation             :string
   :affected_versions       ::affected-versions
   :matching_query          ::security-advisory.matching-query
   :matching_queries        ::security-advisory.matching-queries
   :published_at            ms/TemporalInstant
   :fetched_at              ms/TemporalInstant
   :match_status            [:or :keyword :string]
   :last_evaluated_at       ms/TemporalInstant
   :acknowledged_by         :int
   :acknowledged_at         ms/TemporalInstant
   :last_notified_at        ms/TemporalInstant
   :updated_at              ms/TemporalInstant
   :download_jar_urls       ::download-jar-urls
   :notification_deliveries ::notification-deliveries
   :id                      ms/PositiveInt})

(mr/def ::security-advisory
  "A SecurityAdvisory as selected from the app DB: every column of `:security_advisory`."
  (mu/map-of
   properties
   {:required [:id]
    :optional [:advisory_id :severity :title :description :advisory_url :remediation :affected_versions
               :matching_query :matching_queries :published_at :fetched_at :match_status :last_evaluated_at :acknowledged_by
               :acknowledged_at :last_notified_at :updated_at :download_jar_urls :notification_deliveries]}))

(mr/def ::security-advisory.update
  "What an update (or insert) of a SecurityAdvisory accepts: every column of `:security_advisory` except `id`, all optional."
  (mu/map-of
   properties
   {:optional [:advisory_id :severity :title :description :advisory_url :remediation :affected_versions
               :matching_query :matching_queries :published_at :fetched_at :match_status :last_evaluated_at :acknowledged_by
               :acknowledged_at :last_notified_at :updated_at :download_jar_urls :notification_deliveries]}))

;;; Health checks

(mr/def ::health-check-id
  [:enum
   :supported-version :encryption-secret-key :session-secret-key :legacy-startup-encryption
   :https-site-url :https-redirect :sso-login :scim-provisioning :mfa-required
   :all-users-permissions :notification-channels])

(def health-check-statuses
  "Every status a health check can have. `:unknown` means the check could not tell."
  [:pass :fail :unknown])

(mr/def ::health-check-status
  (into [:enum] health-check-statuses))

(mr/def ::health-check-entity-type
  [:enum :database :collection :group])

(mr/def ::health-check-item
  "The `entity_` keys are named as in task runs. `entity_id` is `\"root\"` for the root collection."
  [:map {:closed true}
   [:status      ::health-check-status]
   [:message     {:optional true} :string]
   [:entity_type {:optional true} ::health-check-entity-type]
   [:entity_id   {:optional true} [:or ms/PositiveInt [:= "root"]]]
   [:entity_name {:optional true} :string]])

(mr/def ::health-check-docs
  "`page` and `anchor` are what the frontend's `useDocsUrl` takes."
  [:map {:closed true}
   [:page   :string]
   [:anchor {:optional true} :string]])

(mr/def ::health-check
  "A check as the API returns it. `items` has at least one entry, so a check always reports something."
  [:map {:closed true}
   [:id               ::health-check-id]
   [:severity         ::severity]
   [:title            :string]
   [:description      :string]
   [:remediation      :string]
   [:docs             ::health-check-docs]
   [:requires_restart :boolean]
   [:status           ::health-check-status]
   [:checked_at       ms/TemporalInstant]
   [:items            [:sequential {:min 1} ::health-check-item]]])
