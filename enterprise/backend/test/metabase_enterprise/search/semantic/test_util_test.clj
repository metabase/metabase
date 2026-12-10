(ns metabase-enterprise.search.semantic.test-util-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.search.semantic.test-util :as semantic.tu]))

(deftest ^:parallel alt-db-name-url-test
  (let [alt-db-name-url #'semantic.tu/alt-db-name-url
        cases           {"jdbc:postgresql://localhost:5432/mb_semantic_search?user=postgres&password=postgres"
                         "jdbc:postgresql://localhost:5432/my_test_db?user=postgres&password=postgres"
                         "jdbc:postgresql://localhost:5432/mb.dotted"
                         "jdbc:postgresql://localhost:5432/my_test_db"
                         "postgres://u:p%40x@localhost/mb?sslrootcert=/etc/ssl/ca.pem"
                         "postgres://u:p%40x@localhost/my_test_db?sslrootcert=/etc/ssl/ca.pem"
                         "jdbc:postgresql://localhost:5432/mb?user=postgres&password=p#ss"
                         "jdbc:postgresql://localhost:5432/my_test_db?user=postgres&password=p#ss"
                         "jdbc:postgresql://[::1]:5432,[::1]:5433/mb?password=a%zz"
                         "jdbc:postgresql://[::1]:5432,[::1]:5433/my_test_db?password=a%zz"
                         "jdbc:postgresql:///mb"
                         "jdbc:postgresql:///my_test_db"
                         "jdbc:postgresql://localhost:5432"
                         "jdbc:postgresql://localhost:5432/my_test_db"}]
    (is (= cases (into {} (map (juxt key #(alt-db-name-url (key %) "my_test_db"))) cases)))
    (testing "a URL without a host or a database throws, and the exception holds no part of the URL"
      (doseq [url ["jdbc:postgresql:mb?password=secret"
                   "jdbc:postgresql://?user=postgres&password=secret"
                   "jdbc:postgresql://postgres:secret@"]]
        (let [e (try (alt-db-name-url url "my_test_db") nil (catch clojure.lang.ExceptionInfo e e))]
          (is (= {:message "The pgvector URL does not have the form scheme://hosts/database."
                  :data    {}
                  :cause   nil}
                 {:message (ex-message e), :data (ex-data e), :cause (ex-cause e)})))))))
