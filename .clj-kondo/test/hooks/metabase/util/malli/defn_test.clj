(ns hooks.metabase.util.malli.defn-test
  (:require
   [clj-kondo.core :as kondo]
   [clojure.string :as str]
   [clojure.test :refer :all]))

(def ^:private checked-types
  #{:metabase/mu-defn-schemas :discouraged-var})

(defn- findings!
  "Lint the forms in `body` in the namespace `ns-name` with the real `.clj-kondo` config, and return the message of each
  finding of [[checked-types]], with its suffix in brackets removed."
  [ns-name body]
  (->> (with-in-str (str "(ns " ns-name " (:require [metabase.util.malli :as mu]))\n" body)
         (kondo/run! {:lint ["-"] :lang :clj :config-dir ".clj-kondo" :cache false}))
       :findings
       (filter (comp checked-types :type))
       (map #(str/replace (:message %) #" \[:metabase/[^\]]+\]$" ""))))

(def ^:private doctor-ns "metabase-enterprise.metabot.doctor.example")

(deftest ^:synchronized complete-schemas-test
  (testing "a public mu/defn with a result schema and a schema for each argument passes"
    (are [body] (= [] (findings! doctor-ns body))
      "(mu/defn f :- :int \"Doc.\" [a :- :int] a)"
      "(mu/defn f :- :int \"Doc.\" [a :- :int & more :- [:* :int]] a)"
      "(mu/defn f :- :int \"Doc.\" [{:keys [x]} :- [:map [:x :int]]] x)"
      "(mu/defn f :- :int \"Doc.\" ([] 1) ([a :- :int] a))"
      "(mu/defn f :- :nil \"Doc.\" [] nil)")))

(deftest ^:synchronized missing-schemas-test
  (testing "a public mu/defn without a result schema"
    (is (= ["Give this public function a result schema: `(mu/defn f :- schema ...)`."]
           (findings! doctor-ns "(mu/defn f \"Doc.\" [a :- :int] a)"))))
  (testing "an argument without a schema, in each arity"
    (is (= ["Give this argument a schema: `arg :- schema`."]
           (findings! doctor-ns "(mu/defn f :- :int \"Doc.\" [a b :- :int] b)")))
    (is (= ["Give this argument a schema: `arg :- schema`."]
           (findings! doctor-ns "(mu/defn f :- :int \"Doc.\" ([] 1) ([a] a))")))
    (is (= ["Give this argument a schema: `arg :- schema`."]
           (findings! doctor-ns "(mu/defn f :- :int \"Doc.\" [a :- :int & more] a)")))))

(deftest ^:synchronized plain-defn-test
  (testing "a public clojure.core/defn is refused in doctor code; a private one is not"
    (is (= ["Write a public function in doctor code with mu/defn and schemas"]
           (findings! doctor-ns "(defn f \"Doc.\" [a] a)")))
    (is (= [] (findings! doctor-ns "(defn- f [a] a) (f 1)")))))

(deftest ^:synchronized private-functions-test
  (testing "private functions need no schemas"
    (are [body] (= [] (findings! doctor-ns body))
      "(mu/defn- f [a] a) (f 1)"
      "(mu/defn ^:private f [a] a) (f 1)"
      "(mu/defn f {:private true} [a] a) (f 1)"
      "(mu/defn f ([a] a) {:private true}) (f 1)")))

(deftest ^:synchronized other-namespaces-test
  (testing "the checks are off outside doctor source namespaces, including doctor tests"
    (are [ns-name] (= [] (findings! ns-name "(mu/defn f \"Doc.\" [a] a) (defn g \"Doc.\" [a] a)"))
      "metabase.task-history.core"
      "metabase-enterprise.metabot.doctor-other"
      "metabase-enterprise.metabot.doctor.tools.warehouse-test")))
