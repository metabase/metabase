(ns metabase-enterprise.data-testing.core
  "What other modules read about saved tests."
  (:require
   [malli.core :as mc]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.test-type :as data-testing.test-type]
   [metabase.driver.util :as driver.u]
   [metabase.premium-features.core :as premium-features]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(mr/def ::untested-subject
  [:merge
   ::data-testing.db/untested-subject
   [:map {:closed true}
    [:type ::data-testing.schema/test-type]]])

(mu/defn- testable-database-ids :- [:sequential ms/PositiveInt]
  []
  (into []
        (comp (filter #(driver.u/supports? (keyword (:engine %)) :transforms/testing %))
              (map :id))
        (data-testing.db/databases)))

(mu/defn untested-subjects :- [:sequential ::untested-subject]
  "Every entity a saved test could run that has none, of each test type, leaving out archived and internal content,
  and with `synced-only?` the entities remote sync doesn't sync. None without the `:transforms-testing` feature."
  [{:keys [synced-only?]} :- [:map [:synced-only? :boolean]]]
  (if-let [database-ids (and (premium-features/has-feature? :transforms-testing)
                             (not-empty (testable-database-ids)))]
    (into []
          (mapcat (fn [test-type]
                    (map #(assoc % :type test-type)
                         ((:untested (data-testing.test-type/spec test-type))
                          {:database-ids database-ids :synced-only? synced-only?}))))
          (mc/children (mr/resolve-schema ::data-testing.schema/test-type)))
    []))
