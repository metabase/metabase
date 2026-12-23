(ns metabase.util.recognitum-test
  (:require
   [clojure.test :refer :all]
   [malli.core :as mc]
   [metabase.util.malli.registry :as mr]
   [metabase.util.recognitum :as u.rec]
   [recognitum.core :as rek]))

(rek/defproven Row [id ^:optional label]
  rek/checks
  (shape [] "the row has a positive id and a string label"
    (or (and (pos-int? id) (or (not (rek/extant? label)) (string? label))) {:id id}))
  ^::u.rec/permission
  (allowed [] "the id is allowed" (not= 13 id))
  ^::u.rec/not-found
  (on-file [] "the id is on file" (not= 404 id)))

(rek/defproven Other [id]
  rek/checks
  (id [] (pos-int? id)))

(def ^:private runs (atom 0))

(rek/defproven Counted [id]
  rek/checks
  (counted [] (swap! runs inc) (if (= 7 id) (throw (ex-info "a bug in the check" {:id id})) (pos-int? id))))

(defn- thrown-data
  [thunk]
  (try (thunk) nil
       (catch clojure.lang.ExceptionInfo e
         (-> (ex-data e)
             (update :failures (comp set keys))
             (assoc :message (ex-message e))))))

(deftest seal!-status-code-test
  (testing "control: a value that passes every check seals"
    (is (rek/sealed? (u.rec/seal! (assoc (rek/draft Row) ::id 1) {}))))
  (testing "a shape failure is a 400 named by the check's doc"
    (is (= {:status-code 400
            :failures    #{::shape}
            :message     "the row has a positive id and a string label"}
           (thrown-data #(u.rec/seal! (assoc (rek/draft Row) ::id -1) {})))))
  (testing "a failed check carrying the permission concern is a 403 with the standard message"
    (is (= {:status-code 403
            :failures    #{::allowed}
            :message     "You don't have permissions to do that."}
           (thrown-data #(u.rec/seal! (assoc (rek/draft Row) ::id 13) {})))))
  (testing "a failed check carrying the not-found concern is a 404 with the standard message"
    (is (= {:status-code 404
            :failures    #{::on-file}
            :message     "Not found."}
           (thrown-data #(u.rec/seal! (assoc (rek/draft Row) ::id 404) {})))))
  (testing "a message for the check wins over the standard message"
    (is (= "not 13" (:message (thrown-data #(u.rec/seal! (assoc (rek/draft Row) ::id 13) {::allowed (fn [_] "not 13")})))))))

(deftest failures-test
  (testing "the ex-data maps each failed check to its failure data"
    (is (= {::shape {:id -1}}
           (try (u.rec/seal! (assoc (rek/draft Row) ::id -1) {})
                (catch clojure.lang.ExceptionInfo e (:failures (ex-data e))))))))

(deftest seal!-message-test
  (testing "a message fn for the failed check is called with the check's failure data"
    (is (= "bad: {:id -1}"
           (:message (thrown-data #(u.rec/seal! (assoc (rek/draft Row) ::id -1)
                                                {::shape (fn [data] (str "bad: " data))}))))))
  (testing "an exception other than a check failure passes through"
    (is (= :recognitum/undeclared-keys
           (:error (thrown-data #(u.rec/seal! (assoc (rek/draft Row) ::id 1 ::nope 2) {})))))
    (testing "a check that throws"
      (is (= {:id 7 :failures #{} :message "a bug in the check"}
             (thrown-data #(u.rec/seal! (assoc (rek/draft Counted) ::id 7) {}))
             (thrown-data #(u.rec/seal-all! [(assoc (rek/draft Counted) ::id 1) (assoc (rek/draft Counted) ::id 7)] {})))))))

(deftest seal-runs-each-check-once-test
  (testing "the seal after the check runs no check again"
    (reset! runs 0)
    (is (rek/sealed? (u.rec/seal! (assoc (rek/draft Counted) ::id 1) {})))
    (is (= 1 @runs)))
  (testing "nor after the check of several drafts"
    (reset! runs 0)
    (is (every? rek/sealed? (u.rec/seal-all! [(assoc (rek/draft Counted) ::id 1) (assoc (rek/draft Counted) ::id 2)] {})))
    (is (= 2 @runs))))

(deftest seal-all!-test
  (testing "control: every draft seals"
    (is (every? rek/sealed? (u.rec/seal-all! [(assoc (rek/draft Row) ::id 1) (assoc (rek/draft Other) ::id 2)] {}))))
  (testing "the error is the first failed draft's, in order"
    (is (= {:status-code 403 :failures #{::allowed} :message "You don't have permissions to do that."}
           (thrown-data #(u.rec/seal-all! [(assoc (rek/draft Row) ::id 1)
                                           (assoc (rek/draft Row) ::id 13)
                                           (assoc (rek/draft Row) ::id -5)]
                                          {}))))))

(rek/defproven Labeled [id label]
  rek/checks
  (id [] (pos-int? id)))

(deftest missing-required-field-test
  (testing "a draft that lacks a required field that no check reads is a bug in the code that made it, not a 400"
    (doseq [thunk [#(u.rec/seal! (assoc (rek/draft Labeled) ::id 1) {})
                   #(u.rec/seal-all! [(assoc (rek/draft Labeled) ::id 1 ::label "a") (assoc (rek/draft Labeled) ::id 1)] {})]]
      (let [data (thrown-data thunk)]
        (is (= [:recognitum/check-failed #{::label}] ((juxt :error :missing) data)))
        (is (nil? (:status-code data)))))))

(def ^:private columns {:required [:a :kind] :optional [:id :b :c]})

(deftest ^:parallel stored-row-test
  (testing "only the listed columns that the row holds, required and optional"
    (is (= {:a 1 :id 2}
           (u.rec/stored-row columns #{} {:a 1 :id 2 :other 3 :created_at "x"}))))
  (testing "a string in a keyword column becomes a keyword; a keyword and nil stay as they are"
    (is (= {:kind :x/y :b "s" :c :k :id nil}
           (u.rec/stored-row columns #{:kind :c :id} {:kind "x/y" :b "s" :c :k :id nil})))))

(mr/def ::table
  [:merge
   [:map {:closed true} [:id pos-int?] [:a :int] [:created_at :string]]
   [:multi {:dispatch :kind} [:x [:map [:b :string]]] [::mc/default :any]]])

(mr/def ::table-columns
  [:map {:closed true} [:creator_id {:optional true} pos-int?]])

(mr/def ::referenced-table
  [:merge ::table-columns [:map {:closed true} [:id pos-int?]]])

(deftest ^:parallel row-schema-test
  (let [schema (u.rec/row-schema columns ::table [:children [:sequential :map]])
        fits?  #(mr/validate schema %)]
    (testing "control: the required columns and a nested row"
      (is (fits? {:a 1 :kind :x :children [{}]})))
    (testing "a required column is required"
      (is (not (fits? {:kind :x :children []}))))
    (testing "an optional column may be absent, and fits its entry when present"
      (is (fits? {:a 1 :kind :x :id 3 :children []}))
      (is (not (fits? {:a 1 :kind :x :id 0 :children []}))))
    (testing "a column fits its entry in the map schema of a :merge"
      (is (not (fits? {:a "1" :kind :x :children []}))))
    (testing "a column with no entry in a map schema fits anything: the :multi gives no entries"
      (is (fits? {:a 1 :kind :x :b 5 :c nil :children []})))
    (testing "a key that is neither a listed column nor a nested row is refused"
      (is (not (fits? {:a 1 :kind :x :created_at "x" :children []}))))
    (testing "a nested row's schema is checked"
      (is (not (fits? {:a 1 :kind :x :children [1]})))))
  (testing "a table schema in the registry, a :merge of a reference and a map"
    (let [schema (u.rec/row-schema {:required [:creator_id] :optional [:id]} ::referenced-table)]
      (is (mr/validate schema {:creator_id 1 :id 2}))
      (is (not (mr/validate schema {:creator_id "1"})))
      (is (not (mr/validate schema {:creator_id 1 :id "2"}))))))

(deftest ^:parallel insert-columns-test
  (testing "a row without its id and its nested rows"
    (is (= {:a 1} (u.rec/insert-columns {:id 1 :a 1 :children []} :children)))
    (is (= {:a 1 :children []} (u.rec/insert-columns {:id 1 :a 1 :children []})))))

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
