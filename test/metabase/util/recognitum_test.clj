(ns metabase.util.recognitum-test
  (:require
   [clojure.test :refer :all]
   [metabase.util.recognitum :as u.rec]
   [recognitum.core :as rec]))

(rec/defproven Row [id ^:optional label]
  rec/checks
  (shape [] "the row has a positive id and a string label"
    (let [m (u.rec/row-entries [id] [label])]
      (or (and (pos-int? (:id m)) (string? (get m :label ""))) m)))
  ^::u.rec/permission
  (allowed [] "the id is allowed" (not= 13 id))
  ^::u.rec/not-found
  (on-file [] "the id is on file" (not= 404 id)))

(rec/defproven Other [id]
  rec/checks
  (id [] (pos-int? id)))

(defn- thrown-data
  [thunk]
  (try (thunk) nil
       (catch clojure.lang.ExceptionInfo e
         (-> (ex-data e)
             (dissoc :failures)
             (assoc :message (ex-message e))))))

(deftest row-entries-test
  (testing "an absent optional field is left out of the row map"
    (is (= {:id 1} (u.rec/row (map->Row {::id 1})))))
  (testing "a present nil is kept in the map a check body sees"
    (is (= {:id 1 :label nil}
           (get-in (rec/check (assoc (rec/draft Row) ::id 1 ::label nil) ::shape) [:failed ::shape :data])))))

(deftest seal!-status-code-test
  (testing "control: a value that passes every check seals"
    (is (rec/sealed? (u.rec/seal! (assoc (rec/draft Row) ::id 1) {}))))
  (testing "a shape failure is a 400 named by the check's doc"
    (is (= {:status-code 400
            :failed      #{::shape}
            :message     "the row has a positive id and a string label"}
           (thrown-data #(u.rec/seal! (assoc (rec/draft Row) ::id -1) {})))))
  (testing "a failed check carrying the permission concern is a 403"
    (is (= 403 (:status-code (thrown-data #(u.rec/seal! (assoc (rec/draft Row) ::id 13) {}))))))
  (testing "a failed check carrying the not-found concern is a 404"
    (is (= 404 (:status-code (thrown-data #(u.rec/seal! (assoc (rec/draft Row) ::id 404) {})))))))

(deftest failures-test
  (testing "the ex-data maps each failed check to its failure data"
    (is (= {::shape {:id -1}}
           (try (u.rec/seal! (assoc (rec/draft Row) ::id -1) {})
                (catch clojure.lang.ExceptionInfo e (:failures (ex-data e))))))))

(deftest seal!-message-test
  (testing "a message fn for the failed check is called with the check's failure data"
    (is (= "bad: {:id -1}"
           (:message (thrown-data #(u.rec/seal! (assoc (rec/draft Row) ::id -1)
                                                {::shape (fn [data] (str "bad: " data))}))))))
  (testing "an exception other than a check failure passes through"
    (is (= :recognitum/undeclared-keys
           (:error (thrown-data #(u.rec/seal! (assoc (rec/draft Row) ::id 1 ::nope 2) {})))))))

(deftest seal-all!-test
  (testing "control: every draft seals"
    (is (every? rec/sealed? (u.rec/seal-all! [(assoc (rec/draft Row) ::id 1) (assoc (rec/draft Other) ::id 2)] {}))))
  (testing "the error is the first failed draft's, by path"
    (is (= {:status-code 403 :failed #{::allowed} :message "the id is allowed"}
           (thrown-data #(u.rec/seal-all! [(assoc (rec/draft Row) ::id 1)
                                           (assoc (rec/draft Row) ::id 13)
                                           (assoc (rec/draft Row) ::id -5)]
                                          {}))))))

(deftest check-row-proven!-test
  (let [value (map->Row {::id 7 ::label "x"})]
    (testing "a row that no bound value describes is refused"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no sealed .*Row value describes"
                            (u.rec/check-row-proven! Row {:id 7 :label "x"}))))
    (testing "a bound value describes a row whose columns equal its entries; other columns are not compared"
      (is (nil? (u.rec/with-proven-rows [value]
                  (u.rec/check-row-proven! Row {:id 7 :label "x" :created_at :whenever})))))
    (testing "the value's id is not compared: an insert has none yet"
      (is (nil? (u.rec/with-proven-rows [(map->Row {::id 7 ::label "x"})]
                  (u.rec/check-row-proven! Row {:label "x"})))))
    (testing "a column that differs from the value's entry is refused"
      (is (thrown? clojure.lang.ExceptionInfo
                   (u.rec/with-proven-rows [value]
                     (u.rec/check-row-proven! Row {:id 7 :label "y"})))))
    (testing "a value of another type does not describe the row"
      (is (thrown? clojure.lang.ExceptionInfo
                   (u.rec/with-proven-rows [(map->Other {::id 7})]
                     (u.rec/check-row-proven! Row {:id 7 :label "x"})))))
    (testing "a draft is not bound"
      (is (thrown? clojure.lang.ExceptionInfo
                   (u.rec/with-proven-rows [(rec/draft value)]
                     (u.rec/check-row-proven! Row {:id 7 :label "x"})))))
    (testing "nested bindings add to the outer ones, and nested seqs are flattened"
      (is (nil? (u.rec/with-proven-rows [[value]]
                  (u.rec/with-proven-rows [(map->Other {::id 1})]
                    (u.rec/check-row-proven! Row {:id 7 :label "x"}))))))))
