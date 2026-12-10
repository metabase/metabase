(ns metabase-enterprise.data-complexity-score.metabot-scope
  "Resolves the internal Metabot's retrieval scope for the `:metabot` catalog."
  (:require
   [metabase-enterprise.data-complexity-score.db :as data-complexity-score.db]
   [metabase.collections.curation :as curation]
   [metabase.metabot.config :as metabot.config]))

(defn internal-metabot-scope
  "The scope `{:curated-only? <bool> :collection-id <nil|Long> :remote-sync-enabled? <bool>}`, matching the filters
  Metabot search applies."
  []
  (let [metabot (data-complexity-score.db/metabot-by-entity-id metabot.config/internal-metabot-id)]
    ;; `use_verified_content` means "verified or curated content only" (see the note in
    ;; `metabase.metabot.models.metabot`). No premium-feature gate, mirroring the search index's
    ;; precomputed `curated` column, whose signals stay set after their features are gone.
    (merge {:curated-only? (boolean (:use_verified_content metabot))
            :collection-id (:collection_id metabot)}
           (curation/curation-opts))))
