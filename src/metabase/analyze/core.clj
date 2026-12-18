(ns metabase.analyze.core
  "API namespace for the `metabase.analyze` module."
  (:require
   [metabase.analyze.classifiers.category]
   [metabase.analyze.classifiers.core]
   [metabase.analyze.classifiers.data-sensitivity]
   [metabase.analyze.classifiers.name]
   [metabase.analyze.db]
   [metabase.analyze.fingerprint.fingerprinters]
   [metabase.analyze.query-results]
   [potemkin :as p]))

(comment
  metabase.analyze.classifiers.category/keep-me
  metabase.analyze.classifiers.core/keep-me
  metabase.analyze.classifiers.data-sensitivity/keep-me
  metabase.analyze.classifiers.name/keep-me
  metabase.analyze.db/keep-me
  metabase.analyze.fingerprint.fingerprinters/keep-me
  metabase.analyze.query-results/keep-me)

(p/import-vars
 [metabase.analyze.classifiers.category
  auto-list-cardinality-threshold
  category-cardinality-threshold]
 [metabase.analyze.classifiers.core
  run-classifiers]
 [metabase.analyze.classifiers.data-sensitivity
  infer-data-sensitivity]
 [metabase.analyze.classifiers.name
  infer-entity-type-by-name
  infer-semantic-type-by-name]
 [metabase.analyze.db
  data-sensitivity-fields
  fields-to-fingerprint
  fields-with-fingerprint-origins
  fingerprint-field-counts
  incomplete-analysis-fields
  name-field-counts
  normal-field-counts
  normal-fields
  table-row-count-estimates]
 [metabase.analyze.fingerprint.fingerprinters
  col-wise
  constant-fingerprinter
  fingerprint-fields]
 [metabase.analyze.query-results
  ResultsMetadata
  insights-rf])
