(ns metabase.util.recognitum.write-test
  (:require
   [clojure.test :refer :all]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.recognitum :as u.rec]
   [metabase.util.recognitum.toucan :as u.rec.toucan]
   [recognitum.core :as rek]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(rek/defproven Note [id]
  rek/checks
  (id [] (pos-int? id)))

(rek/defproven Memo [id]
  rek/checks
  (id [] (pos-int? id)))

(defn- thrown-data
  [thunk]
  (try (thunk) nil
       (catch clojure.lang.ExceptionInfo e
         (ex-data e))))

(defn- sealed
  [type]
  (rek/seal (assoc (rek/draft type) ::id 1)))

(deftest with-proven-write-test
  (testing "control: with sealed values of the type, the body runs with the models open"
    (is (= [true false]
           (u.rec/with-proven-write [::note-model] Note [(sealed Note) (sealed Note)]
             (mapv u.rec/open? [::note-model ::other-model])))))
  (testing "a set of types takes a value of any of them"
    (is (= :ran (u.rec/with-proven-write [::note-model] #{Note Memo} [(sealed Note) (sealed Memo)] :ran))))
  (testing "a draft, a plain map, nil and a sealed value of another type are each refused with a 500 before the body runs"
    (doseq [x [(assoc (rek/draft Note) ::id 1) {::id 1} nil (sealed Memo)]]
      (let [ran? (atom false)]
        (is (= {:status-code 500 :types [(.getName Note)]}
               (thrown-data #(u.rec/with-proven-write [::note-model] Note [(sealed Note) x]
                               (reset! ran? true)))))
        (is (false? @ran?)))))
  (testing "inside a named exception of every model, the values are not checked"
    (is (= :ran (u.rec/with-unproven-write [::note-model ::other-model] "a test of the waiver"
                  (u.rec/with-proven-write [::note-model ::other-model] Note [(assoc (rek/draft Note) ::id 1)]
                    :ran)))))
  (testing "a named exception of only some of the models waives nothing"
    (is (= {:status-code 500 :types [(.getName Note)]}
           (thrown-data #(u.rec/with-unproven-write [::note-model] "a test of the waiver"
                           (u.rec/with-proven-write [::note-model ::other-model] Note [{::id 1}]
                             :ran))))))
  (testing "the models that one with-proven-write opened are not an exception for another inside it"
    (is (= {:status-code 500 :types [(.getName Note)]}
           (thrown-data #(u.rec/with-proven-write [::note-model] Note [(sealed Note)]
                           (u.rec/with-proven-write [::note-model] Note [{::id 1}]
                             :ran))))))
  (testing "no values prove no write: the body runs with the models closed"
    (doseq [values [[] nil]]
      (is (= [false false]
             (u.rec/with-proven-write [::note-model ::other-model] Note values
               (mapv u.rec/open? [::note-model ::other-model]))))))
  (testing "no values close the models that a with-proven-write around it opened, and those of a named exception stay open"
    (is (= [false true true]
           (u.rec/with-unproven-write [::other-model] "a test of the closing"
             (u.rec/with-proven-write [::note-model ::third-model] #{Note} [(sealed Note)]
               (u.rec/with-proven-write [::note-model ::other-model] Note []
                 (mapv u.rec/open? [::note-model ::other-model ::third-model])))))))
  (testing "an opening opens its models for its body only"
    (is (= [true true]
           (u.rec/with-unproven-write [::other-model] "a test of the opening"
             (u.rec/with-proven-write [::note-model] Note [(sealed Note)]
               (mapv u.rec/open? [::note-model ::other-model])))))
    (is (= [false false] (mapv u.rec/open? [::note-model ::other-model])))))

(deftest with-proven-models-closed-test
  (testing "the models that a with-proven-write opened are closed in the body, and open again after it"
    (is (= [false true]
           (u.rec/with-proven-write [::note-model] Note [(sealed Note)]
             [(u.rec/with-proven-models-closed (u.rec/open? ::note-model))
              (u.rec/open? ::note-model)]))))
  (testing "a named exception stays open"
    (is (= [true false]
           (u.rec/with-unproven-write [::other-model] "a test of the closing"
             (u.rec/with-proven-write [::note-model] Note [(sealed Note)]
               (u.rec/with-proven-models-closed
                 (mapv u.rec/open? [::other-model ::note-model]))))))))

(deftest check-instance!-test
  (testing "control: a value of the class is returned"
    (let [note (sealed Note)]
      (is (identical? note (u.rec/check-instance! Note note)))))
  (testing "a sealed value of another type, a draft, a plain map and nil are refused with a 500"
    (doseq [x [(sealed Memo) (assoc (rek/draft Note) ::id 1) {::id 1} nil]]
      (is (= {:status-code 500 :types [(.getName Note)]}
             (thrown-data #(u.rec/check-instance! Note x))))))
  (testing "a value whose type was defined again since is no longer sealed, and is refused with a 500"
    (let [define (fn [check]
                   (binding [*ns* (the-ns 'metabase.util.recognitum.write-test)]
                     (eval `(rek/defproven ~'Redefined [~'id] rek/checks (~'id [] (~check ~'id))))
                     (eval 'Redefined)))
          before ^Class (define 'pos-int?)
          value  (rek/seal (assoc (rek/draft before) ::id 1))]
      (is (identical? value (u.rec/check-instance! before value)))
      (define 'int?)
      (is (= {:status-code 500 :types [(.getName before)]}
             (thrown-data #(u.rec/check-instance! before value)))))))

;;; ---------------------------------------------- The guard ----------------------------------------------

(rek/defproven GroupRow [name]
  rek/checks
  (name [] (string? name)))

(rek/defproven OtherGroupRow [name]
  rek/checks
  (name [] (string? name)))

;; two models of the permissions group table: one proven, as a model file makes its model, and one not
(derive ::guarded :model/PermissionsGroup)
(derive ::unguarded :model/PermissionsGroup)
(u.rec.toucan/proven-model! ::guarded)

(defn- insert-group!
  "A write function of `::guarded`, as a model file has them."
  [{::keys [name] :as row}]
  (u.rec/with-proven-write [::guarded] GroupRow [row]
    (t2/insert! ::guarded {:name name})))

(defn- guard-refusal
  [thunk]
  (try (thunk) nil
       (catch clojure.lang.ExceptionInfo e
         (select-keys (ex-data e) [:status-code :model]))))

(defn- group-row
  [type group-name]
  (rek/seal (assoc (rek/draft type) ::name group-name)))

(deftest guard-test
  (t2/with-transaction [_conn nil {:rollback-only true}]
    (testing "control: a write function given a sealed value of its type inserts"
      (insert-group! (group-row GroupRow "recognitum guard 1"))
      (is (t2/exists? ::guarded :name "recognitum guard 1")))
    (testing "an insert, an update and a save! outside a write function fail with a 500"
      (is (= {:status-code 500 :model ::guarded}
             (guard-refusal #(t2/insert! ::guarded {:name "recognitum guard 2"}))))
      (is (= {:status-code 500 :model ::guarded}
             (guard-refusal #(t2/update! ::guarded {:name "recognitum guard 1"} {:name "recognitum guard 3"}))))
      (is (= {:status-code 500 :model ::guarded}
             (guard-refusal #(t2/save! (assoc (t2/select-one ::guarded :name "recognitum guard 1") :name "recognitum guard 4")))))
      (is (= #{"recognitum guard 1"} (t2/select-fn-set :name ::guarded :name [:like "recognitum guard %"]))))
    (testing "the refusal says what to call"
      (is (re-find #"write functions of its model namespace"
                   (try (t2/insert! ::guarded {:name "recognitum guard 2"}) ""
                        (catch clojure.lang.ExceptionInfo e (ex-message e))))))
    (testing "the write function refuses a plain map and a sealed value of another type, and inserts nothing"
      (is (= 500 (:status-code (thrown-data #(insert-group! {::name "recognitum guard 5"})))))
      (is (= 500 (:status-code (thrown-data #(insert-group! (group-row OtherGroupRow "recognitum guard 5"))))))
      (is (not (t2/exists? ::guarded :name "recognitum guard 5"))))
    (testing "a write function that opens another model, or an opening of another model, does not open this one"
      (is (= {:status-code 500 :model ::guarded}
             (guard-refusal #(u.rec/with-proven-write [::note-model] GroupRow [(group-row GroupRow "recognitum guard 5")]
                               (t2/insert! ::guarded {:name "recognitum guard 5"})))))
      (is (= {:status-code 500 :model ::guarded}
             (guard-refusal #(u.rec/with-unproven-write [::note-model] "a test of the guard"
                               (t2/insert! ::guarded {:name "recognitum guard 5"}))))))
    (testing "an opening that names the model lets the write through, and lets the write function take a draft"
      (u.rec/with-unproven-write [::guarded] "a test of the guard"
        (t2/update! ::guarded {:name "recognitum guard 1"} {:name "recognitum guard 6"})
        (insert-group! (assoc (rek/draft GroupRow) ::name "recognitum guard 7")))
      (is (= #{"recognitum guard 6" "recognitum guard 7"}
             (t2/select-fn-set :name ::guarded :name [:like "recognitum guard %"]))))
    (testing "a delete is not guarded"
      (t2/delete! ::guarded :name "recognitum guard 6")
      (is (not (t2/exists? ::guarded :name "recognitum guard 6"))))
    (testing "the guard runs no statement: an insert through a write function counts what an insert of an unguarded model of the same table counts"
      (is (= (t2/with-call-count [n]
               (t2/insert! ::unguarded {:name "recognitum guard 8"})
               (n))
             (t2/with-call-count [n]
               (insert-group! (group-row GroupRow "recognitum guard 9"))
               (n)))))))
