(ns metabase-enterprise.data-testing.test-type
  "[[spec]]: what the module needs to know about each type of saved test."
  (:require
   [metabase.util.malli :as mu]))

(defmulti spec
  "How the module handles the saved tests of `test-type`, or nil for a test type this version does not know, such as one
  a newer node wrote into the run history:

  - `:model`: the model of those tests;
  - `:run-topics`: the audit topics of their runs, `{:start topic :timeout topic}`;
  - `:subject`: a function of a saved test that returns the thing it tests, or nil when that is gone;
  - `:untested`: a function of `{:database-ids :synced-only?}` that returns the subjects a test could run on those
    Databases that have no saved test, leaving out archived and internal content, with `synced-only?` the ones remote
    sync doesn't sync."
  {:arglists '([test-type])}
  identity)

(defmethod spec :default [_test-type] nil)

(defmulti saved-test-spec
  "The `:metabase-enterprise.data-testing.models/saved-test-spec` of the saved-test `model`. Every saved-test model
  derives from `:metabase-enterprise.data-testing.models/saved-test` and gives its spec once."
  {:arglists '([model])}
  keyword)

(mu/defn saved-test-spec-of-type :- [:maybe :map]
  "The [[saved-test-spec]] of the tests of `test-type`, or nil for a test type this version does not know."
  [test-type :- :keyword]
  (some-> (:model (spec test-type)) saved-test-spec))
