(ns metabase.queries.core
  (:require
   [metabase.queries.cached-result]
   [metabase.queries.card]
   [metabase.queries.card-write-checks]
   [metabase.queries.db]
   [metabase.queries.metadata]
   [metabase.queries.models.card]
   [metabase.queries.models.card.metadata]
   [metabase.queries.models.parameter-card]
   [metabase.queries.models.query]
   [metabase.queries.models.stored-result]
   [metabase.queries.models.stored-result-use]
   [metabase.queries.sandbox-questions]
   [metabase.query-processor.card]
   [potemkin :as p]))

(comment metabase.queries.cached-result/keep-me
         metabase.queries.card/keep-me
         metabase.queries.card-write-checks/keep-me
         metabase.queries.metadata/keep-me
         metabase.queries.models.card/keep-me
         metabase.queries.models.card.metadata/keep-me
         metabase.queries.models.parameter-card/keep-me
         metabase.queries.models.query/keep-me
         metabase.queries.models.stored-result/keep-me
         metabase.queries.models.stored-result-use/keep-me
         metabase.queries.sandbox-questions/keep-me
         metabase.query-processor.card/keep-me)

(p/import-vars
 [metabase.queries.card
  card-param-constraints
  card-param-values
  card-param-remapped-value]
 [metabase.queries.db
  card-newest-runs
  card-newest-success-started-at
  card-query-info
  card-summary
  cards-queries-info
  not-referenced-run]
 [metabase.queries.models.card
  can-delete?
  card-read-check-columns
  check-shared-dashboard-timeline-permissions!
  check-new-dashboard-questions-timeline-permissions
  check-newly-exposed-dashcards-timeline-permissions!
  check-shared-dashboard-timeline-permissions-for-card-ids!
  check-new-card-goal-references
  check-new-dashboard-questions-goal-permissions
  card-reads-parameters?
  card-exposed-timeline-ids
  dashcard-hides-card-events?
  with-copy-source-card]
 [metabase.queries.card-write-checks
  actual-collection-id
  check-allowed-to-create-card!
  check-allowed-to-run-query!
  check-allowed-to-update-card!
  check-allowed-to-update-cards!
  check-card-can-be-saved!]
 [metabase.queries.metadata
  batch-fetch-card-metadata
  ;; TODO does this belong here, or in the `dashboards` module?
  batch-fetch-dashboard-metadata
  batch-fetch-query-metadata]
 [metabase.queries.models.card
  check-not-sandbox-questions
  current-card-schema-version
  model?
  sandbox-question?
  native-audit-db-query?
  sole-dashboard-id
  starting-card-schema-version
  timeline-events-supported-display?
  visible-metric-cards-where-clause]
 [metabase.queries.sandbox-questions
  copy-questions!
  fresh-copy-differences]
 [metabase.queries.models.card.metadata
  infer-metadata-with-model-overrides
  maybe-async-result-metadata
  refresh-metadata]
 [metabase.queries.models.parameter-card
  check-new-parameter-source-card-permissions
  check-parameter-source-card-permissions
  parameter-source-cards-readable?
  values-source-card-id
  values-source-card-ids]
 [metabase.queries.models.query
  average-execution-time-ms
  query->database-and-table-ids
  save-queries-and-update-average-execution-times!]
 [metabase.queries.cached-result
  allowed-chart-sorts
  assert-can-view-cached-result!
  cached-result-view-answers
  cached-dataset]
 [metabase.queries.models.stored-result-use
  assert-can-view-card-snapshots!
  carry-pairings-for-document!]
 [metabase.query-processor.card
  parameter-template-tag?])

(p/import-def metabase.queries.models.card/populate-cards-query-fields populate-cards-query-fields)

(p/import-def metabase.query-processor.card/template-tag-parameters card-template-tag-parameters)
