(ns hooks.clojure.core.ns-test
  (:require
   [clj-kondo.hooks-api :as hooks]
   [clj-kondo.impl.utils]
   [clojure.test :refer :all]
   [hooks.clojure.core.ns]))

(defn- lint-ns [form config]
  (binding [clj-kondo.impl.utils/*ctx* {:config     config
                                        :ignores    (atom nil)
                                        :findings   (atom [])
                                        :namespaces (atom {})}]
    (hooks.clojure.core.ns/lint-ns {:node   (hooks/parse-string
                                             (binding [*print-meta* true]
                                               (pr-str form)))
                                    :config config})
    @(:findings clj-kondo.impl.utils/*ctx*)))

(defn- lint-modules [form config]
  (lint-ns form (assoc-in config [:linters :metabase/modules :level] :warning)))

(deftest ^:parallel explicit-nonparallel-namespace-metadata-test
  (let [config {:linters {:metabase/validate-deftest {:level :warning}}}]
    (testing "Hawk's supported namespace marker passes"
      (is (empty? (lint-ns '(ns ^:synchronized example.test) config))))
    (testing "the verbose Hawk spelling is not accepted as Metabase style"
      (is (=? [{:type    :metabase/validate-deftest
                :message #(re-find #"Use `\^:synchronized` instead" %)}]
              (lint-ns '(ns ^{:parallel false} example.test) config))))
    (testing "the legacy marker explains that Hawk ignores it"
      (is (=? [{:type    :metabase/validate-deftest
                :message #(re-find #"`\^:synchronous` is ignored by Hawk" %)}]
              (lint-ns '(ns ^:synchronous example.test) config))))))

(deftest ^:parallel module-checker-allowed-modules-test
  (are [task-namespace] (=? [{:message "Module task should not be used in the api module. [:metabase/modules api :uses]"
                              :type :metabase/modules}]
                            (lint-modules
                             '(ns metabase.api.search
                                (:require
                                 [metabase.request.core :as request]
                                 [task-namespace :as task]))
                             '{:metabase/modules {api     {:uses #{request}}
                                                  request {:api #{metabase.request.core}}}}))
    metabase.task
    metabase.task.core))

(deftest ^:parallel module-checker-api-namespaces-test
  (is (=? [{:message "Namespace metabase.search.config is not an allowed external API namespace for the search module. [:metabase/modules search :api]"
            :type :metabase/modules}]
          (lint-modules
           '(ns metabase.api.search
              (:require
               [metabase.search.config :as search.config]
               [metabase.search.core :as search]))
           '{:metabase/modules {api    {:uses #{search}}
                                search {:api  #{metabase.search.core}}}}))))

(deftest ^:parallel module-checker-empty-api-test
  (is (=? [{:message "Namespace metabase.embeddings.core is not an allowed external API namespace for the embeddings module. [:metabase/modules embeddings :api]"
            :type :metabase/modules}]
          (lint-modules
           '(ns metabase.metabot.core
              (:require
               [metabase.embeddings.core :as embeddings]))
           '{:metabase/modules {metabot   {:uses #{embeddings}}
                                embeddings {:api #{}}}}))))

(deftest ^:parallel module-checker-friends-test
  (is (= []
         (lint-modules
          '(ns metabase.search-rest.api
             (:require
              [metabase.search.config :as search.config]
              [metabase.search.core :as search]))
          '{:metabase/modules {search      {:api     #{metabase.search.core}
                                            :friends #{search-rest}}
                               search-rest {:uses #{search}}}}))))

(deftest ^:parallel module-checker-api-namespaces-ignore-test
  (is (empty? (lint-modules
               '(ns metabase.api.search
                  (:require
                   ^{:clj-kondo/ignore [:metabase/modules]}
                   [metabase.search.config :as search.config]
                   [metabase.search.core :as search]))
               '{:metabase/modules {api    {:uses #{search}}
                                    search {:api #{metabase.search.core}}}}))))

(deftest ^:parallel module-checker-enterprise-test
  (is (=? [{:message "Module search should not be used in the enterprise/search module. [:metabase/modules enterprise/search :uses]"
            :type :metabase/modules}]
          (lint-modules
           '(ns metabase-enterprise.search.core
              (:require
               [metabase.search.core :as search]))
           '{:metabase/modules {search {:api #{metabase.search.core}}}}))))

(deftest ^:parallel require-newlines-test
  (binding [clj-kondo.impl.utils/*ctx* {:config     {:linters {:metabase/require-shape-checker {:level :warnings}}}
                                        :ignores    (atom nil)
                                        :findings   (atom [])
                                        :namespaces (atom {})}]
    (hooks.clojure.core.ns/lint-ns {:node (hooks/parse-string "
(ns metabase.task.cache
  (:require [metabase.task.bunny]
            [metabase.task.rabbit]))")})
    (is (=? [{:message "Put your requires on a newline from the :require keyword [:metabase/require-shape-checker]",
              :type    :metabase/require-shape-checker}]
            @(:findings clj-kondo.impl.utils/*ctx*)))))

(deftest ^:parallel basic-thread-factory-imports-test
  (let [config {:linters {:metabase/discourage-thread-factory {:level :warning}}}]
    (are [form] (=? [{:type :metabase/discourage-thread-factory}]
                    (lint-ns form config))
      '(ns example (:import (org.apache.commons.lang3.concurrent BasicThreadFactory)))
      '(ns example (:import (org.apache.commons.lang3.concurrent BasicThreadFactory$Builder)))
      '(ns example (:import org.apache.commons.lang3.concurrent.BasicThreadFactory))
      '(ns example (:import org.apache.commons.lang3.concurrent.BasicThreadFactory$Builder)))
    (testing "other imports are not flagged"
      (is (empty? (lint-ns '(ns example (:import (java.util.concurrent ThreadFactory Executors))) config))))))

(deftest ^:parallel import-shape-checker-vector-test
  (is (=? [{:type    :metabase/import-shape-checker
            :message "Write :import entries as lists, e.g. (java.util UUID) [:metabase/import-shape-checker]"}]
          (lint-ns '(ns example (:import [java.util UUID]))
                   {:linters {:metabase/import-shape-checker {:level :warning}}}))))

(deftest ^:parallel import-shape-checker-symbol-test
  (is (=? [{:type :metabase/import-shape-checker}]
          (lint-ns '(ns example (:import java.util.UUID))
                   {:linters {:metabase/import-shape-checker {:level :warning}}}))))

(deftest ^:parallel import-shape-checker-list-test
  (is (= []
         (lint-ns '(ns example (:import (java.util UUID) (java.io File)))
                  {:linters {:metabase/import-shape-checker {:level :warning}}}))))

(deftest ^:parallel import-shape-checker-multiple-clauses-test
  (is (=? [{:type :metabase/single-import-clause}
           {:type :metabase/import-shape-checker}
           {:type :metabase/import-shape-checker}
           {:type :metabase/import-shape-checker}]
          (lint-ns '(ns example
                      (:import [java.util UUID])
                      (:import [java.io File] java.net.URI))
                   {:linters {:metabase/single-import-clause {:level :warning}
                              :metabase/import-shape-checker {:level :warning}}}))))

(deftest ^:parallel single-import-clause-test
  (is (=? [{:type    :metabase/single-import-clause
            :message "Merge this into the ns form's first :import clause [:metabase/single-import-clause]"}]
          (lint-ns '(ns example (:import (java.util UUID)) (:import (java.io File)))
                   {:linters {:metabase/single-import-clause {:level :warning}}}))))

(deftest ^:parallel single-import-clause-one-clause-test
  (is (= []
         (lint-ns '(ns example (:require [clojure.string :as str]) (:import (java.util UUID) (java.io File)))
                  {:linters {:metabase/single-import-clause {:level :warning}}}))))

(deftest ^:parallel import-shape-checker-ignore-test
  (is (= []
         (lint-ns '(ns example (:import ^{:clj-kondo/ignore [:metabase/import-shape-checker]} [java.util UUID]))
                  {:linters {:metabase/import-shape-checker {:level :warning}}}))))

(deftest ^:parallel single-import-clause-ignore-test
  (is (= []
         (lint-ns '(ns example
                     (:import (java.util UUID))
                     ^{:clj-kondo/ignore [:metabase/single-import-clause]} (:import (java.io File)))
                  {:linters {:metabase/single-import-clause {:level :warning}}}))))
