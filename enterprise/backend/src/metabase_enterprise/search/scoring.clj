(ns metabase-enterprise.search.scoring
  (:require
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.search.appdb.scoring :as appdb.scoring]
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
