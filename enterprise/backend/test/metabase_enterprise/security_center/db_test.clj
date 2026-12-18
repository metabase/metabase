(ns metabase-enterprise.security-center.db-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.security-center.db :as security-center.db]
   [metabase.test :as mt]))

(deftest ^:synchronized reads-over-partitions-test
  (let [user-ids #{(mt/user->id :rasta) (mt/user->id :crowberto) (mt/user->id :lucky)}]
    (testing "a map from partitions"
      (is (= user-ids
             (set (keys (security-center.db/user-summaries-by-id user-ids)))))
      (is (= (security-center.db/user-summaries-by-id user-ids)
             (mt/with-partition-size 2 (security-center.db/user-summaries-by-id user-ids)))))))

(deftest advisories-with-statuses-reducible-rows-outlive-reduction-test
  (testing "rows collected from the reducible stay readable, with a changed key, after its ResultSet closes"
    ;; a range no other test uses tells this row apart from advisories that parallel tests insert
    (let [ranges [{:min "1.0.1" :fixed "1.0.2"}]]
      (mt/with-temp [:model/SecurityAdvisory _ {:advisory_id       "SC-T5-ACTIVE"
                                                :title             "x"
                                                :description       "x"
                                                :remediation       "x"
                                                :severity          "critical"
                                                :match_status      "active"
                                                :affected_versions ranges
                                                :published_at      #t "2026-04-01T00:00:00Z"
                                                :updated_at        #t "2026-04-01T00:00:00Z"}]
        (let [rows (into [] (map #(assoc % :match_status :resolved))
                         (security-center.db/advisories-with-statuses-reducible #{:active}))]
          (is (= [{:severity :critical :acknowledged_at nil :match_status :resolved :affected_versions ranges}]
                 (into [] (comp (filter (comp #{ranges} :affected_versions)) (map #(into {} %))) rows))))))))
