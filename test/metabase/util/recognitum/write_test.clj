(ns metabase.util.recognitum.write-test
  (:require
   [clojure.edn :as edn]
   [clojure.java.classpath :as classpath]
   [clojure.test :refer :all]
   [clojure.tools.namespace.find :as ns.find]
   [metabase.events.core :as events]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.recognitum :as u.rec]
   [metabase.util.recognitum.toucan]
   [recognitum.core :as rec]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(rec/defproven Note [id]
  rec/checks
  (id [] (pos-int? id)))

(rec/defproven Memo [id]
  rec/checks
  (id [] (pos-int? id)))

(defn- thrown-data
  [thunk]
  (try (thunk) nil
       (catch clojure.lang.ExceptionInfo e
         (ex-data e))))

(extend-protocol u.rec/Write
  Note
  (-write! [_] @#'u.rec/*open-models*)

  Memo
  (-write! [_] @#'u.rec/*open-models*))

(u.rec/proven-model! ::note-model Note)

(defn- sealed
  [type]
  (rec/seal (assoc (rec/draft type) ::id 1)))

(deftest write!-test
  (testing "control: a sealed value is written, with the models its type proves open"
    (is (= #{::note-model} (u.rec/write! (sealed Note)))))
  (testing "a value of a type that proves no model opens none"
    (is (= #{} (u.rec/write! (sealed Memo)))))
  (testing "a draft and a plain map are refused with a 500"
    (is (= 500 (:status-code (thrown-data #(u.rec/write! (assoc (rec/draft Note) ::id 1))))))
    (is (= 500 (:status-code (thrown-data #(u.rec/write! {::id 1}))))))
  (testing "an opening opens its models for its body only"
    (is (= #{::note-model ::other-model}
           (u.rec/with-unproven-write [::other-model] "a test of the opening"
             (u.rec/write! (sealed Note)))))
    (is (= #{} @#'u.rec/*open-models*))))

(deftest check-instance!-test
  (testing "control: a value of the class is returned"
    (let [note (sealed Note)]
      (is (identical? note (u.rec/check-instance! Note note)))))
  (testing "a sealed value of another type, a draft, a plain map and nil are refused with a 500"
    (doseq [x [(sealed Memo) (assoc (rec/draft Note) ::id 1) {::id 1} nil]]
      (is (= {:status-code 500 :type (.getName Note)}
             (thrown-data #(u.rec/check-instance! Note x)))))))

(defn- load-write-namespaces!
  []
  (doseq [ns-sym (ns.find/find-namespaces (classpath/system-classpath))
          :when  (re-find #"\.db\.write$" (str ns-sym))]
    (require ns-sym)))

(deftest write-extenders-are-recognitum-types-test
  (testing "every class that `u.rec/Write` is extended to is a recognitum type"
    (load-write-namespaces!)
    (is (seq (extenders u.rec/Write)))
    (is (= [] (remove #(isa? % recognitum.proof.Proven) (extenders u.rec/Write))))))

(deftest proven-models-are-the-lint-models-test
  (testing "the models that the guard protects are the models of the lint's `:models` config"
    (load-write-namespaces!)
    (is (= (set (keys (get-in (edn/read-string (slurp ".clj-kondo/config.edn"))
                              [:linters :metabase/unproven-write :models])))
           ;; the models of this namespace's own tests are not Toucan models of the application
           (set (filter #(= "model" (namespace %)) (descendants ::u.rec/proven-model)))))))

;;; ---------------------------------------------- The guard ----------------------------------------------

(rec/defproven GroupRow [name]
  rec/checks
  (name [] (string? name)))

(rec/defproven UnlistedGroupRow [name]
  rec/checks
  (name [] (string? name)))

(extend-protocol u.rec/Write
  GroupRow
  (-write! [{::keys [name]}]
    (t2/insert! ::guarded {:name name}))

  UnlistedGroupRow
  (-write! [{::keys [name]}]
    (t2/insert! ::guarded {:name name})))

;; two models of the permissions group table: one proven, one not
(derive ::guarded :model/PermissionsGroup)
(derive ::unguarded :model/PermissionsGroup)
(u.rec/proven-model! ::guarded GroupRow)

;; the permissions group model publishes lifecycle events; these test models publish none
(defmethod events/spec ::guarded [_model] {})
(defmethod events/spec ::unguarded [_model] {})

(defn- guard-refusal
  [thunk]
  (try (thunk) nil
       (catch clojure.lang.ExceptionInfo e
         (select-keys (ex-data e) [:status-code :model]))))

(defn- group-row
  [type group-name]
  (rec/seal (assoc (rec/draft type) ::name group-name)))

(deftest guard-test
  (t2/with-transaction [_conn nil {:rollback-only true}]
    (testing "control: write! of a value whose type proves the model inserts"
      (u.rec/write! (group-row GroupRow "recognitum guard 1"))
      (is (t2/exists? ::guarded :name "recognitum guard 1")))
    (testing "an insert, an update and a save! outside write! fail with a 500"
      (is (= {:status-code 500 :model ::guarded}
             (guard-refusal #(t2/insert! ::guarded {:name "recognitum guard 2"}))))
      (is (= {:status-code 500 :model ::guarded}
             (guard-refusal #(t2/update! ::guarded {:name "recognitum guard 1"} {:name "recognitum guard 3"}))))
      (is (= {:status-code 500 :model ::guarded}
             (guard-refusal #(t2/save! (assoc (t2/select-one ::guarded :name "recognitum guard 1") :name "recognitum guard 4")))))
      (is (= #{"recognitum guard 1"} (t2/select-fn-set :name ::guarded :name [:like "recognitum guard %"]))))
    (testing "a value of a type that does not prove the model, or an opening of another model, does not open it"
      (is (= {:status-code 500 :model ::guarded}
             (guard-refusal #(u.rec/write! (group-row UnlistedGroupRow "recognitum guard 5")))))
      (is (= {:status-code 500 :model ::guarded}
             (guard-refusal #(u.rec/with-unproven-write [::note-model] "a test of the guard"
                               (t2/insert! ::guarded {:name "recognitum guard 5"}))))))
    (testing "an opening that names the model lets the write through"
      (u.rec/with-unproven-write [::guarded] "a test of the guard"
        (t2/update! ::guarded {:name "recognitum guard 1"} {:name "recognitum guard 6"}))
      (is (t2/exists? ::guarded :name "recognitum guard 6")))
    (testing "a delete is not guarded"
      (t2/delete! ::guarded :name "recognitum guard 6")
      (is (not (t2/exists? ::guarded :name "recognitum guard 6"))))
    (testing "the guard runs no statement: an insert through write! counts what an insert of an unguarded model of the same table counts"
      (is (= (t2/with-call-count [n]
               (t2/insert! ::unguarded {:name "recognitum guard 7"})
               (n))
             (t2/with-call-count [n]
               (u.rec/write! (group-row GroupRow "recognitum guard 8"))
               (n)))))))
