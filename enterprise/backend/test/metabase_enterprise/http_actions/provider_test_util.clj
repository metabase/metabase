(ns metabase-enterprise.http-actions.provider-test-util
  (:require
   [metabase-enterprise.http-actions.providers :as providers]
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase.util.malli :as mu]
   [metabase.util.yaml :as yaml]))

(set! *warn-on-reflection* true)

(def ^:private fixtures-dir "metabase/actions/test_providers")

(defn fixture-providers
  "The providers that only tests use, loaded from `test_resources/metabase/actions/test_providers` the way the shipped
  ones are."
  []
  (yaml/load-dir fixtures-dir #(mu/validate-throw ::http-actions.schema/provider %)))

(defn do-with-fixture-providers! [thunk]
  (with-redefs [providers/extra-providers (fixture-providers)]
    (thunk)))

(defmacro with-fixture-providers
  "Run `body` with the fixture providers, GitHub, next to the shipped ones, for every thread."
  [& body]
  `(do-with-fixture-providers! (fn [] ~@body)))
