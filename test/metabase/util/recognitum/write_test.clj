(ns metabase.util.recognitum.write-test
  (:require
   [clojure.java.classpath :as classpath]
   [clojure.test :refer :all]
   [clojure.tools.namespace.find :as ns.find]
   [metabase.util.recognitum :as u.rec]
   [recognitum.core :as rec]))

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

(deftest write-extenders-are-recognitum-types-test
  (testing "every class that `u.rec/Write` is extended to is a recognitum type"
    (doseq [ns-sym (ns.find/find-namespaces (classpath/system-classpath))
            :when (re-find #"\.db\.write$" (str ns-sym))]
      (require ns-sym))
    (is (seq (extenders u.rec/Write)))
    (is (= [] (remove #(isa? % recognitum.proof.Proven) (extenders u.rec/Write))))))
