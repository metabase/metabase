(ns metabase.collections.util-test
  (:require
   [clojure.test :refer :all]
   [metabase.collections.models.collection :as collection]
   [metabase.collections.util :as collections.util]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :test-users))

(deftest with-effective-ancestors-personal-collection-name-test
  (testing "a personal collection among the ancestors has its name in the locale of the user"
    (mt/with-mock-i18n-bundles! {"fr" {:messages {"{0} {1}''s Personal Collection" "Collection personnelle de {0} {1}"}}}
      (let [{personal-id :id :as personal} (collection/user->personal-collection (mt/user->id :rasta))]
        (mt/with-temp [:model/Collection child {:name "Finches" :location (collection/children-location personal)}]
          (mt/with-test-user :rasta
            (mt/with-user-locale "fr"
              (doseq [collections [[child] [child personal]]]
                (is (=? [{:id personal-id :name "Collection personnelle de Rasta Toucan"}]
                        (->> (t2/hydrate collections :effective_location)
                             (map #(hash-map :collection %))
                             collections.util/with-effective-ancestors
                             (map collections.util/present-collection)
                             first
                             :collection
                             :effective_ancestors)))))))))))
