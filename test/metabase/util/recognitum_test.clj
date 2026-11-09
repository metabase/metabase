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
             (update :failures (comp set keys))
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
            :failures    #{::shape}
            :message     "the row has a positive id and a string label"}
           (thrown-data #(u.rec/seal! (assoc (rec/draft Row) ::id -1) {})))))
  (testing "a failed check carrying the permission concern is a 403 with the standard message"
    (is (= {:status-code 403
            :failures    #{::allowed}
            :message     "You don't have permissions to do that."}
           (thrown-data #(u.rec/seal! (assoc (rec/draft Row) ::id 13) {})))))
  (testing "a failed check carrying the not-found concern is a 404 with the standard message"
    (is (= {:status-code 404
            :failures    #{::on-file}
            :message     "Not found."}
           (thrown-data #(u.rec/seal! (assoc (rec/draft Row) ::id 404) {})))))
  (testing "a message for the check wins over the standard message"
    (is (= "not 13" (:message (thrown-data #(u.rec/seal! (assoc (rec/draft Row) ::id 13) {::allowed (fn [_] "not 13")})))))))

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
    (is (= {:status-code 403 :failures #{::allowed} :message "You don't have permissions to do that."}
           (thrown-data #(u.rec/seal-all! [(assoc (rec/draft Row) ::id 1)
                                           (assoc (rec/draft Row) ::id 13)
                                           (assoc (rec/draft Row) ::id -5)]
                                          {}))))))

(deftest row-test
  (testing "a row type's value describes the row of its entries, with unqualified keys"
    (is (= {:id 7 :label "x"} (u.rec/row (map->Row {::id 7 ::label "x"}))))))

(deftest sealed-rows-of?-test
  (let [sealed (u.rec/seal! (assoc (rec/draft Row) ::id 1) {})
        other  (u.rec/seal! (assoc (rec/draft Other) ::id 1) {})]
    (testing "a list of sealed rows of the class"
      (is (u.rec/sealed-rows-of? Row [sealed sealed]))
      (is (u.rec/sealed-rows-of? Row [])))
    (testing "not a list"
      (is (not (u.rec/sealed-rows-of? Row #{sealed})))
      (is (not (u.rec/sealed-rows-of? Row nil))))
    (testing "an element that is unsealed or of another class"
      (is (not (u.rec/sealed-rows-of? Row [sealed (assoc (rec/draft Row) ::id 1)])))
      (is (not (u.rec/sealed-rows-of? Row [sealed other]))))))

(deftest ^:parallel explanation-text-test
  (testing "a key and its errors"
    (is (= "active: should be a boolean"
           (u.rec/explanation-text {:active ["should be a boolean"]}))))
  (testing "a nested map"
    (is (= "payload: card_id: missing required key"
           (u.rec/explanation-text {:payload {:card_id ["missing required key"]}}))))
  (testing "a list of maps under a key names each failing element by its index"
    (is (= "handlers 1: recipients 0: user_id: missing required key; handlers 2: active: should be a boolean"
           (u.rec/explanation-text {:handlers [nil
                                               {:recipients [{:user_id ["missing required key"]}]}
                                               {:active ["should be a boolean"]}]}))))
  (testing "a list that holds lists stays printed as data"
    (is (= "emails: [nil [\"should be a string\"]]"
           (u.rec/explanation-text {:emails [nil ["should be a string"]]}))))
  (testing "a list of maps outside any key stays printed as data"
    (is (= "[{:path [:id], :type :malli.core/missing-key}]"
           (u.rec/explanation-text [{:path [:id] :type :malli.core/missing-key}])))))
