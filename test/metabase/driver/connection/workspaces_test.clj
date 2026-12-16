(ns metabase.driver.connection.workspaces-test
  (:require
   [clojure.test :refer :all]
   [metabase.driver.connection.workspaces :as driver.w]))

(deftest ^:parallel maybe-swap-details-test
  (testing "maybe-swap-details merges swap map into details"
    (driver.w/with-swapped-connection-details 1 {:user "swap-user" :password "swap-pass"}
      (is (= {:host "localhost" :user "swap-user" :password "swap-pass"}
             (driver.w/maybe-swap-details 1 {:host "localhost" :user "original-user" :password "original-pass"})))))
  (testing "maybe-swap-details returns details unchanged when no swap exists"
    (driver.w/with-swapped-connection-details 1 {:user "swap-user"}
      (is (= {:host "localhost" :user "original-user"}
             (driver.w/maybe-swap-details 2 {:host "localhost" :user "original-user"})))))
  (testing "maybe-swap-details supports deep merge for nested maps"
    (driver.w/with-swapped-connection-details 1 {:ssl {:key-store-password "new-pass"}}
      (is (= {:host "localhost" :ssl {:enabled true :key-store-password "new-pass"}}
             (driver.w/maybe-swap-details 1 {:host "localhost" :ssl {:enabled true :key-store-password "old-pass"}})))))
  (testing "deep merge adds new keys to nested maps"
    (driver.w/with-swapped-connection-details 1 {:ssl {:new-key "new-value"}}
      (is (= {:host "localhost" :ssl {:enabled true :new-key "new-value"}}
             (driver.w/maybe-swap-details 1 {:host "localhost" :ssl {:enabled true}})))))
  (testing "deep merge replaces nested map with non-map value"
    (driver.w/with-swapped-connection-details 1 {:ssl "disabled"}
      (is (= {:host "localhost" :ssl "disabled"}
             (driver.w/maybe-swap-details 1 {:host "localhost" :ssl {:enabled true :key-store "path"}})))))
  (testing "deep merge adds nested map where none existed"
    (driver.w/with-swapped-connection-details 1 {:ssl {:enabled true}}
      (is (= {:host "localhost" :ssl {:enabled true}}
             (driver.w/maybe-swap-details 1 {:host "localhost"})))))
  (testing "deep merge works with multiple levels of nesting"
    (driver.w/with-swapped-connection-details 1 {:advanced {:ssl {:cert {:path "/new/path"}}}}
      (is (= {:host "localhost" :advanced {:timeout 30 :ssl {:enabled true :cert {:path "/new/path"}}}}
             (driver.w/maybe-swap-details 1 {:host "localhost" :advanced {:timeout 30 :ssl {:enabled true :cert {:path "/old/path"}}}})))))
  (testing "nested swaps for the same database throw an exception"
    (driver.w/with-swapped-connection-details 1 {:user "outer"}
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Nested connection detail swaps are not supported"
           (driver.w/with-swapped-connection-details 1 {:user "inner"}
             nil))))))

(deftest ^:parallel maybe-swap-details-database-name-test
  (testing "swap of :db also replaces :dbname, which names the same database in the details of some Databases"
    (are [details expected] (= expected
                               (driver.w/with-swapped-connection-details 1 {:db "copy"}
                                 (driver.w/maybe-swap-details 1 details)))
      {:user "u" :db "source"}                  {:user "u" :db "copy"}
      {:user "u" :dbname "source"}              {:user "u" :db "copy" :dbname "copy"}
      {:user "u" :db "source" :dbname "source"} {:user "u" :db "copy" :dbname "copy"}
      ;; the MySQL driver connects to `:dbname` when the key is there, even when its value is nil
      {:user "u" :db "source" :dbname nil}      {:user "u" :db "copy" :dbname "copy"}))
  (testing "swap that names :dbname itself is applied as it is"
    (is (= {:db "a" :dbname "b"}
           (driver.w/with-swapped-connection-details 1 {:db "a" :dbname "b"}
             (driver.w/maybe-swap-details 1 {:dbname "source"})))))
  (testing "swap without :db leaves :dbname alone"
    (is (= {:user "v" :dbname "source"}
           (driver.w/with-swapped-connection-details 1 {:user "v"}
             (driver.w/maybe-swap-details 1 {:user "u" :dbname "source"}))))))
