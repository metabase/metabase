(ns metabase.warehouse-schema.schema-test
  (:require
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.util.malli.registry :as mr]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]))

(deftest dimension-type-test
  (testing "a Dimension is internal or external, as a keyword or a string"
    (is (= {:type :internal} (lib/normalize ::warehouse-schema.schema/dimension.update {:type "internal"})))
    (is (not (mr/validate ::warehouse-schema.schema/dimension.update {:type :http})))))

(deftest fingerprint-origin-collected-at-is-a-utc-instant-test
  (testing "an ISO-8601 instant in UTC is accepted"
    (doseq [t ["2026-01-02T03:04:05Z" "2026-01-02T03:04:05.123456Z"]]
      (is (mr/validate ::warehouse-schema.schema/field.fingerprint-origin {:source :sample, :collected-at t}))))
  (testing "a string that is not an instant in UTC is refused"
    (doseq [t ["2026-13-99Tnonsense Z" "2026-01-01T00:00:00+01:00Z"]]
      (is (not (mr/validate ::warehouse-schema.schema/field.fingerprint-origin {:source :sample, :collected-at t}))
          t))))

(deftest external-dimension-needs-field-test
  (let [bad {:type "external", :name "Remapped", :human_readable_field_id nil}]
    (testing "an external Dimension without a human-readable Field is a 400"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"require a human readable field id"
                            (lib/normalize ::warehouse-schema.schema/dimension bad {:throw? true}))))
    (testing "so is a serialized one"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"require a human readable field id"
                            (lib/normalize ::warehouse-schema.schema/external-dimension bad {:throw? true}))))
    (testing "an external Dimension with its Field, or a body without one of the two columns, passes"
      (is (= {:id 1, :type :external, :human_readable_field_id 1}
             (lib/normalize ::warehouse-schema.schema/dimension.update
                            {:id 1, :type "external", :human_readable_field_id 1} {:throw? true})))
      (is (= {:id 1, :human_readable_field_id nil}
             (lib/normalize ::warehouse-schema.schema/dimension.update
                            {:id 1, :human_readable_field_id nil} {:throw? true})))
      (is (= {:id 1, :type :external}
             (lib/normalize ::warehouse-schema.schema/dimension.update {:id 1, :type "external"} {:throw? true}))))))
