(ns metabase-enterprise.transforms-python.models.python-library-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.transforms-python.models.python-library :as python-library]
   [metabase-enterprise.transforms-python.schema :as transforms-python.schema]
   [metabase.events.test-util :as events.tu]
   [metabase.models.interface :as mi]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(deftest update-python-library-source-test
  (testing "update-python-library-source!"
    (testing "creates new record when none exists"
      (t2/delete! :model/PythonLibrary)
      (is (=? {:source "def new_func(): return 1"
               :path "common.py"
               :id integer?
               :created_at some?
               :updated_at some?}
              (python-library/update-python-library-source! "common" "def new_func(): return 1")))
      (is (= 1 (t2/count :model/PythonLibrary)))
      (is (= "def new_func(): return 1"
             (t2/select-one-fn :source :model/PythonLibrary))))
    (testing "updates existing record"
      (is (= 1 (t2/count :model/PythonLibrary)))
      (is (=? {:source "def updated_func(): return 2"
               :path "common.py"
               :id integer?
               :created_at some?
               :updated_at some?}
              (python-library/update-python-library-source! "common" "def updated_func(): return 2")))
      (is (= 1 (t2/count :model/PythonLibrary)) "Should not create duplicate")
      (is (= "def updated_func(): return 2"
             (t2/select-one-fn :source :model/PythonLibrary))))))

(deftest get-python-library-by-path-test
  (testing "get-python-library-by-path"
    (testing "returns library when path is valid"
      (t2/delete! :model/PythonLibrary)
      (python-library/update-python-library-source! "common" "def test(): pass")
      (is (=? {:source "def test(): pass"
               :path "common.py"
               :id integer?
               :created_at some?
               :updated_at some?}
              (python-library/get-python-library-by-path "common"))))))

(deftest normalize-path-test
  (testing "normalize-path function"
    (testing "adds .py extension when missing"
      (is (= "common.py" (#'python-library/normalize-path "common"))))
    (testing "doesn't duplicate .py extension"
      (is (= "common.py" (#'python-library/normalize-path "common.py"))))
    (testing "works with paths that already have .py extension when updating"
      (t2/delete! :model/PythonLibrary)
      (python-library/update-python-library-source! "common.py" "def test(): pass")
      (is (=? {:source "def test(): pass"
               :path "common.py"
               :id integer?
               :created_at some?
               :updated_at some?}
              (python-library/get-python-library-by-path "common.py")))
      ;; Verify we can also access it without .py
      (is (=? {:source "def test(): pass"
               :path "common.py"}
              (python-library/get-python-library-by-path "common"))))))

(deftest is-default-cleared-by-a-source-change-test
  (testing "Saving the default library with its source unchanged keeps it the default one"
    (t2/delete! :model/PythonLibrary)
    (t2/insert! :model/PythonLibrary {:path "common.py" :source "" :entity_id (u/generate-nano-id) :is_default true})
    (python-library/update-python-library-source! "common" "")
    (is (true? (t2/select-one-fn :is_default :model/PythonLibrary :path "common.py"))))
  (testing "while changing its source makes it no longer the default one"
    (python-library/update-python-library-source! "common" "def f(): pass")
    (is (false? (t2/select-one-fn :is_default :model/PythonLibrary :path "common.py")))))

(deftest recreated-library-is-the-built-in-one-test
  (testing "A recreated common.py takes the built-in entity_id, and is the default one only with an empty source"
    (doseq [[source default?] [["" true] ["def f(): pass" false]]]
      (testing (pr-str source)
        (t2/delete! :model/PythonLibrary)
        (python-library/update-python-library-source! "common" source)
        (is (=? {:entity_id python-library/builtin-entity-id :is_default default?}
                (t2/select-one :model/PythonLibrary :path "common.py")))))))

(deftest only-common-path-is-written-by-request-test
  (t2/delete! :model/PythonLibrary)
  (testing "a request path other than common is refused by the request schema"
    (is (not (mr/validate ::transforms-python.schema/python-library.request-path "other")))
    (is (mr/validate ::transforms-python.schema/python-library.request-path "common"))
    (is (mr/validate ::transforms-python.schema/python-library.request-path "common.py")))
  (testing "a library of another path that is stored or imported is accepted by the model"
    (let [id (t2/insert-returning-pk! :model/PythonLibrary {:path "shared" :source "" :entity_id (u/generate-nano-id)})]
      (is (= "shared.py" (t2/select-one-fn :path :model/PythonLibrary :id id)))
      (t2/update! :model/PythonLibrary :id id {:source "def helper(): pass"})
      (is (= "def helper(): pass" (t2/select-one-fn :source :model/PythonLibrary :id id))))))

(deftest write-function-statement-counts-do-not-grow-with-rows-test
  (mt/with-model-cleanup [:model/PythonLibrary]
    (let [create! (fn [n]
                    (python-library/create-python-libraries! (mapv (fn [_] {:path (mt/random-name) :source "a = 1"}) (range n))))
          counted (fn [write! n]
                    (let [ids (mapv :id (create! n))]
                      (events.tu/statement-count! #(write! ids))))
          update! (fn [ids] (python-library/update-python-libraries! (mapv (fn [row-id] (assoc {:source "a = 2"} :id row-id)) ids)))]
      (testing "creating libraries"
        (let [creating #(events.tu/statement-count! (fn [] (create! %)))]
          (creating 1)
          (is (= (creating 2) (creating 6)))))
      (testing "updating libraries"
        (counted update! 1)
        (is (= (counted update! 2) (counted update! 6))))
      (testing "deleting libraries"
        (counted python-library/delete-python-libraries! 1)
        (is (= (counted python-library/delete-python-libraries! 2)
               (counted python-library/delete-python-libraries! 6)))))))

(deftest create-python-libraries-with-different-key-sets-test
  (mt/with-model-cleanup [:model/PythonLibrary]
    (let [[plain flagged] (python-library/create-python-libraries! [{:path "plain_lib" :source "x = 1"}
                                                                    {:path "flagged_lib" :source "y = 2" :is_default true}])]
      (is (false? (t2/select-one-fn :is_default :model/PythonLibrary :id (:id plain))))
      (is (true? (t2/select-one-fn :is_default :model/PythonLibrary :id (:id flagged)))))))

(deftest mixed-state-update-statement-counts-do-not-grow-with-rows-test
  (mt/with-model-cleanup [:model/PythonLibrary]
    (let [counted (fn [n]
                    (let [libraries (python-library/create-python-libraries!
                                     (mapv (fn [i] {:path (mt/random-name) :source (if (even? i) "a = 9" "a = 1") :is_default (odd? i)}) (range n)))]
                      (events.tu/statement-count!
                       #(python-library/update-python-libraries! (mapv (fn [row-id] (assoc {:source "a = 9"} :id row-id)) (mapv :id libraries))))))]
      (counted 1)
      (is (= (counted 2) (counted 6))))))

(deftest permission-hydration-statements-do-not-grow-with-rows-test
  (mt/with-current-user (mt/user->id :rasta)
    (let [hydrate (fn [n]
                    (t2/with-call-count [call-count]
                      (let [rows (doall (t2/hydrate (mapv #(t2/instance :model/PythonLibrary {:id %}) (range 1 (inc n)))
                                                    :can_read :can_write))]
                        {:statements (call-count)
                         :values     (mapv (juxt mi/can-read? :can_write) rows)})))]
      (hydrate 1)
      (is (= (:statements (hydrate 2)) (:statements (hydrate 6))))
      (testing "each row gets the one answer for a user who is neither a superuser nor a data analyst"
        (is (= (repeat 6 [false (python-library/current-user-can-write?)]) (:values (hydrate 6))))))))
