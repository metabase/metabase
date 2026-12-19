(ns metabase-enterprise.data-testing.test-type
  "[[spec]]: what the module needs to know about each type of saved test.")

(defmulti spec
  "How the module handles the saved tests of `test-type`, or nil for a test type this version does not know, such as one
  a newer node wrote into the run history:

  - `:model`: the model of those tests;
  - `:run-topics`: the audit topics of their runs, `{:start topic :timeout topic}`;
  - `:subject`: a function of a saved test that returns the thing it tests, or nil when that is gone;
  - `:subject-model`: the model of that thing, whose Revisions a run records;
  - `:subject-key`: the column of a saved test that holds the id of that thing;
  - `:subject-definition-keys`: the keys of that thing that a run reads; an edit of the value under one of them changes
    what the test tests;
  - `:untested`: a function of `{:database-ids :synced-only?}` that returns the subjects a test could run on those
    Databases that have no saved test, leaving out archived and internal content, with `synced-only?` the ones remote
    sync doesn't sync."
  {:arglists '([test-type])}
  identity)

(defmethod spec :default [_test-type] nil)
