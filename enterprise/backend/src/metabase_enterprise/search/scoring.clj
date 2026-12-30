(ns metabase-enterprise.search.scoring
  (:require
   [metabase.api.common :as api]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.search.appdb.scoring :as appdb.scoring]
   [metabase.search.config :as search.config]
   ;; the in-place engine's enterprise scoring, until the engine is removed (BOT-2874)
   ^{:clj-kondo/ignore [:deprecated-namespace]}
   [metabase.search.in-place.scoring :as scoring]
   [metabase.search.scoring :as search.scoring]))

;; Each `:expr` is built per search, because its cast depends on the app DB type.
(def ^:private enterprise-scorers
  {:verified            {:expr #(search.scoring/truthy :verified)
                         :pred #(and (search.scoring/verified-counts?)
                                     (premium-features/has-feature? :content-verification))}})

(defn- additional-scorers
  "Which additional scorers are active?"
  []
  (into {}
        (keep (fn [[k {:keys [expr pred]}]]
                (when (pred)
                  [k (expr)])))
        enterprise-scorers))

(defenterprise scorers
  "Return the select-item expressions used to calculate the score for each search result."
  :feature :none
  [search-ctx view-count-percentiles]
  (merge (appdb.scoring/base-scorers search-ctx view-count-percentiles) (additional-scorers)))

;; ------------ LEGACY ----------

(defn- official-collection-score
  "1 for an item outside the Library in an official or remote-synced collection, while that kind of collection is one
  of [[search.scoring/official-collection-columns]], else 0, as the Library tier is 0 by default."
  [{:keys [collection_authority_level collection_is_remote_synced collection_type]}]
  (let [columns (set (search.scoring/official-collection-columns))]
    (if (and (not (search.scoring/library-collection-type? collection_type))
             (or (and (columns :official_collection) (= "official" collection_authority_level))
                 (and (columns :is_remote_synced) (api/bit->boolean collection_is_remote_synced))))
      1
      0)))

(defn- verified-score
  "A scorer for verified items."
  [{:keys [moderated_status]}]
  (if (and (= "verified" moderated_status) (search.scoring/verified-counts?))
    1
    0))

(def ^:private legacy-scorers
  {:official-collection official-collection-score
   :verified            verified-score})

(defn- legacy-name [k]
  (if (= k :official-collection)
    "official collection score"
    (name k)))

(defn- legacy-score-result [k result]
  {:name   (legacy-name k)
   :score  (let [f (get legacy-scorers k)]
             (f result))
   :weight (search.config/weight {} k)})

(defn- legacy-scorer-keys
  "The legacy scorers that apply: the official collection score while a feature gives it a column, and each additional
  scorer."
  []
  (cond->> (keys (additional-scorers))
    (seq (search.scoring/official-collection-columns)) (cons :official-collection)))

(defenterprise score-result
  "Scoring implementation that adds the verified score with the content verification feature, and the official
  collection score, for items outside the Library in official or remote-synced collections, with the official
  collections or the remote sync feature."
  :feature :none
  [result]
  (into (scoring/weights-and-scores result)
        (map #(legacy-score-result % result))
        (legacy-scorer-keys)))
