(ns metabase.test.test-runner-test
  (:require
   [babashka.fs :as fs]
   [clojure.java.classpath :as classpath]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [clojure.tools.namespace.find :as ns.find]
   [clojure.tools.reader :as reader]
   [clojure.tools.reader.reader-types :as reader.types]
   [metabase.test-runner :as test-runner]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs])
  (:import
   (java.io File)))

(set! *warn-on-reflection* true)

(defn- temp-file
  ^File [directory relative-path content]
  (let [file (fs/file directory relative-path)]
    (.mkdirs (.getParentFile file))
    (spit file content)
    file))

(defn- call-with-in-memory-test-namespaces!
  "Create temporary in-memory namespaces with test vars, mark them loaded so `require` finds them without classpath
  files, invoke `thunk`, and clean them up afterward."
  [specs thunk]
  (let [loaded-libs-ref @(ns-resolve 'clojure.core '*loaded-libs*)]
    (try
      (doseq [{:keys [ns-symbol ns-meta test-name test-meta]} specs]
        (let [created-ns (create-ns ns-symbol)]
          (when ns-meta
            (alter-meta! created-ns merge ns-meta))
          (intern created-ns
                  (with-meta test-name (merge {:test (constantly nil)} test-meta))
                  (constantly nil))
          (dosync (alter loaded-libs-ref conj ns-symbol))))
      (thunk)
      (finally
        (doseq [{:keys [ns-symbol]} specs]
          (remove-ns ns-symbol)
          (dosync (alter loaded-libs-ref disj ns-symbol)))))))

(defn- found-test-symbols
  [options]
  (into #{} (map symbol) (test-runner/find-tests options)))

(deftest ^:parallel skip-tests-file-test
  (testing "names in :skip-tests-file join the ignored vars, and the option itself is not passed on"
    (let [file (doto (File/createTempFile "skip-tests" ".txt") .deleteOnExit)]
      (spit file "metabase.a-test/alpha-test\n\n  metabase.b-test/beta->gamma-test  \n")
      (is (=? {:ignored         {:vars #{"metabase.a-test/alpha-test"
                                         "metabase.b-test/beta->gamma-test"
                                         "metabase.c-test/kept-test"}}
               :skip-tests-file (symbol "nil #_\"key is not present.\"")}
              (test-runner/parse-options {:ignored         {:vars #{"metabase.c-test/kept-test"}}
                                          :skip-tests-file (str file)}))))))

(def ^:private ci-only-tags
  "The tags that CI jobs give to `:only-tags`."
  [:mb/app-db-migrations-test :mb/driver-tests :mb/transforms-python-test :mb/upload-tests])

(def ^:private ci-only-tags-set
  (set ci-only-tags))

(def ^:private ci-tag-names
  (set (map name ci-only-tags)))

(deftest ^:parallel may-have-only-tags?-test
  (let [file (doto (File/createTempFile "tagged" ".clj") .deleteOnExit)]
    (spit file "(ns a-test)\n\n(deftest ^:mb/driver-tests b-test)\n")
    (is (test-runner/may-have-only-tags? file [:mb/driver-tests]))
    (is (not (test-runner/may-have-only-tags? file [:mb/driver-tests :mb/transforms-python-test :mb/upload-tests])))))

(deftest find-tests-only-directory-prefilters-only-tags-test
  (fs/with-temp-dir [root {:prefix "test-runner-only-tags"}]
    (let [tagged-ns     'metabase.test-runner-only-dir-tagged-test
          expected-test 'metabase.test-runner-only-dir-tagged-test/tagged-test
          directory     (fs/file root "standard")
          non-test-dir  (fs/file root "non_test_suffix")]
      (call-with-in-memory-test-namespaces!
       [{:ns-symbol tagged-ns
         :ns-meta   {:mb/app-db-migrations-test true}
         :test-name 'tagged-test}]
       (fn []
         (temp-file directory "tagged_test.clj"
                    (format "(ns ^:mb/app-db-migrations-test %s)\n" tagged-ns))
         (temp-file directory "untagged_test.clj"
                    "(ns metabase.not-on-classpath-untagged-test)\n")
         (temp-file directory "no_ns_form.clj"
                    "(def value 1)\n")
         (temp-file non-test-dir "schema_migrations_test/impl.clj"
                    (format "(ns ^:mb/app-db-migrations-test %s)\n" tagged-ns))
         (temp-file non-test-dir "helper/impl.clj"
                    "(ns metabase.not-on-classpath-untagged-helper)\n")
         (testing "control: without :only-tags, an untagged namespace in :only directory is loaded"
           (is (thrown? java.io.FileNotFoundException
                        (doall (test-runner/find-tests {:only (str directory)})))))
         (testing ":only directory string skips files lacking the text of :only-tags and returns matching test vars"
           (is (= #{expected-test}
                  (found-test-symbols {:only      (str directory)
                                       :only-tags [:mb/app-db-migrations-test]}))))
         (testing ":only java.io.File directory skips files lacking the text of :only-tags"
           (is (= #{expected-test}
                  (found-test-symbols {:only      directory
                                       :only-tags [:mb/app-db-migrations-test]}))))
         (testing ":only collection of directories skips files lacking the text of :only-tags"
           (is (= #{expected-test}
                  (found-test-symbols {:only      [(str directory)]
                                       :only-tags [:mb/app-db-migrations-test]}))))
         (testing ":only directory skips files that only contain a subset of multiple :only-tags"
           (is (empty? (test-runner/find-tests {:only      (str directory)
                                                :only-tags [:mb/app-db-migrations-test :mb/upload-tests]}))))
         (testing "non-_test.clj files are discovered when tagged and skipped when untagged"
           (is (thrown? java.io.FileNotFoundException
                        (doall (test-runner/find-tests {:only (str non-test-dir)}))))
           (is (= #{expected-test}
                  (found-test-symbols {:only      (str non-test-dir)
                                       :only-tags [:mb/app-db-migrations-test]}))))
         (testing "non-existent :only path returns empty"
           (is (empty? (test-runner/find-tests {:only (str (fs/file root "does-not-exist"))})))))))))

(deftest find-tests-single-file-bypasses-tag-text-prefilter-and-matches-hawk-test
  (fs/with-temp-dir [root {:prefix "test-runner-single-file"}]
    (let [tagged-without-text-ns 'metabase.test-runner-single-without-text-test
          tagged-with-text-ns    'metabase.test-runner-single-with-text-test
          untagged-ns            'metabase.test-runner-single-untagged-test
          excluded-dir-ns        'metabase.test-runner-single-excluded-dir-test
          non-metabase-ns        'dev.test-runner-single-non-metabase-test
          excluded-dir           (fs/file root "src")
          other-dir              (fs/file root "other")
          without-tag-text-file  (temp-file other-dir "without_tag_text_test.clj"
                                            (format "(ns %s)\n" tagged-without-text-ns))
          _with-tag-text-file    (temp-file other-dir "with_tag_text_test.clj"
                                            (format "(ns ^:mb/app-db-migrations-test %s)\n" tagged-with-text-ns))
          untagged-file          (temp-file other-dir "untagged_test.clj"
                                            (format "(ns %s)\n" untagged-ns))
          excluded-single-file   (temp-file excluded-dir "excluded_single_test.clj"
                                            (format "(ns %s)\n" excluded-dir-ns))
          non-matching-ns-file   (temp-file other-dir "other_ns_test.clj"
                                            (format "(ns %s)\n" non-metabase-ns))]
      (call-with-in-memory-test-namespaces!
       [{:ns-symbol tagged-without-text-ns
         :ns-meta   {:mb/app-db-migrations-test true}
         :test-name 'without-tag-text-test}
        {:ns-symbol tagged-with-text-ns
         :ns-meta   {:mb/app-db-migrations-test true}
         :test-name 'with-tag-text-test}
        {:ns-symbol untagged-ns
         :test-name 'untagged-test}
        {:ns-symbol excluded-dir-ns
         :test-name 'in-excluded-dir-test}
        {:ns-symbol non-metabase-ns
         :test-name 'non-metabase-test}]
       (fn []
         (testing "control: directory mode skips a file lacking literal tag text and finds only the file with tag text"
           (is (= #{'metabase.test-runner-single-with-text-test/with-tag-text-test}
                  (found-test-symbols {:only                (str other-dir)
                                       :only-tags           [:mb/app-db-migrations-test]
                                       :exclude-directories [(str excluded-dir)]}))))
         (testing "explicit single file with :only-tags bypasses text pre-filtering and selects the named file"
           (is (= #{'metabase.test-runner-single-without-text-test/without-tag-text-test}
                  (found-test-symbols {:only                (str without-tag-text-file)
                                       :only-tags           [:mb/app-db-migrations-test]
                                       :exclude-directories [(str excluded-dir)]}))))
         (testing "explicit single file still applies real Hawk :only-tags metadata filtering"
           (is (empty? (test-runner/find-tests {:only                (str untagged-file)
                                                :only-tags           [:mb/app-db-migrations-test]
                                                :exclude-directories [(str excluded-dir)]}))))
         (testing "explicit single file inside an excluded directory is still discovered (matching stock Hawk)"
           (doseq [target [(str excluded-single-file)
                           (str excluded-dir "/./excluded_single_test.clj")
                           (str other-dir "/../src/excluded_single_test.clj")]]
             (testing target
               (is (= #{'metabase.test-runner-single-excluded-dir-test/in-excluded-dir-test}
                      (found-test-symbols {:only                target
                                           :exclude-directories [(str excluded-dir)]}))))))
         (testing "explicit single file outside :namespace-pattern is still discovered (matching stock Hawk)"
           (is (= #{'dev.test-runner-single-non-metabase-test/non-metabase-test}
                  (found-test-symbols {:only (str non-matching-ns-file)})))
           (is (= #{'metabase.test-runner-single-without-text-test/without-tag-text-test}
                  (found-test-symbols {:only              (str without-tag-text-file)
                                       :only-tags         [:mb/app-db-migrations-test]
                                       :namespace-pattern #"^metabase\.other\..*"}))))
         (testing "explicit single files under dev/test/ are not filtered by default exclusions or :namespace-pattern"
           (doseq [[file-path ns-symbol resource-path]
                   [["dev/test/metabase/core/modules_test.clj"
                     'metabase.core.modules-test
                     "metabase/core/modules_test.clj"]
                    ["dev/test/dev/modules_config_test.clj"
                     'dev.modules-config-test
                     "dev/modules_config_test.clj"]]]
             (testing file-path
               (if (io/resource resource-path)
                 (let [expected (found-test-symbols {:only ns-symbol})]
                   (is (seq expected))
                   (is (= expected (found-test-symbols {:only file-path}))))
                 (is (thrown-with-msg? java.io.FileNotFoundException
                                       (re-pattern (str/replace resource-path ".clj" ""))
                                       (doall (test-runner/find-tests {:only file-path})))))))))))))

(deftest find-tests-excluded-directory-boundaries-and-normalization-test
  (fs/with-temp-dir [root {:prefix "test-runner-excluded-dirs"}]
    (let [included-ns     'metabase.test-runner-excluded-dir-included-test
          expected-test   'metabase.test-runner-excluded-dir-included-test/included-test
          excluded-dir    (fs/file root "src")
          sibling-dir     (fs/file root "src_extra")
          other-dir       (fs/file root "other")
          gitlibs-root    (fs/file root ".gitlibs/libs")
          gitlibs-dir     (fs/file root ".gitlibs/libs/some-lib/test")
          not-gitlibs-dir (fs/file root ".gitlibs/libs_extra/test")]
      (.mkdirs other-dir)
      (.mkdirs (fs/file root ".gitlibs/x"))
      (call-with-in-memory-test-namespaces!
       [{:ns-symbol included-ns
         :ns-meta   {:mb/app-db-migrations-test true}
         :test-name 'included-test}]
       (fn []
         (temp-file excluded-dir "excluded_test.clj"
                    "(ns ^:mb/app-db-migrations-test metabase.not-on-classpath-in-excluded-dir-test)\n")
         (temp-file gitlibs-dir "gitlibs_test.clj"
                    "(ns ^:mb/app-db-migrations-test metabase.not-on-classpath-in-gitlibs-test)\n")
         (temp-file sibling-dir "sibling_test.clj"
                    (format "(ns ^:mb/app-db-migrations-test %s)\n" included-ns))
         (temp-file not-gitlibs-dir "libs_extra_test.clj"
                    (format "(ns ^:mb/app-db-migrations-test %s)\n" included-ns))
         (testing "excluded directory is skipped with exact, trailing-dot, and non-prefix parent-segment paths"
           (doseq [target [(str excluded-dir)
                           (str excluded-dir "/.")
                           (str other-dir "/../src")]]
             (testing target
               (is (empty? (test-runner/find-tests {:only                target
                                                    :exclude-directories [nil (str excluded-dir)]})))
               (is (empty? (test-runner/find-tests {:only                target
                                                    :only-tags           [:mb/app-db-migrations-test]
                                                    :exclude-directories [nil (str excluded-dir)]}))))))
         (testing "sibling directory sharing a string prefix (src_extra vs src) is not excluded"
           (is (= #{expected-test}
                  (found-test-symbols {:only                (str sibling-dir)
                                       :exclude-directories [nil (str excluded-dir)]})))
           (is (= #{expected-test}
                  (found-test-symbols {:only                (str sibling-dir)
                                       :only-tags           [:mb/app-db-migrations-test]
                                       :exclude-directories [nil (str excluded-dir)]}))))
         (testing "partial :namespace-pattern does not match (re-matches, not re-find)"
           (is (empty? (test-runner/find-tests {:only                (str sibling-dir)
                                                :namespace-pattern   #"test-runner-excluded-dir"
                                                :exclude-directories [(str excluded-dir)]}))))
         (testing "scanning a parent directory skips nested excluded subdirectories while discovering siblings"
           (is (= #{expected-test}
                  (found-test-symbols {:only                (str root)
                                       :exclude-directories [(str excluded-dir)
                                                             (str not-gitlibs-dir)]})))
           (is (= #{expected-test}
                  (found-test-symbols {:only                (str root)
                                       :only-tags           [:mb/app-db-migrations-test]
                                       :exclude-directories [(str excluded-dir)
                                                             (str not-gitlibs-dir)]}))))
         (testing ".gitlibs/libs (exact, child, and unnormalized) is excluded while .gitlibs/libs_extra is not"
           (doseq [target [(str gitlibs-root)
                           (str gitlibs-dir)
                           (str root "/.gitlibs/x/../libs/some-lib/test")]]
             (testing target
               (is (empty? (test-runner/find-tests {:only                target
                                                    :exclude-directories []})))))
           (is (= #{expected-test}
                  (found-test-symbols {:only                (str not-gitlibs-dir)
                                       :exclude-directories []}))))
         (testing "default relative :exclude-directories excludes ./test_config and absolute test_config paths"
           (doseq [target ["./test_config"
                           (.getAbsolutePath (io/file "test_config"))]]
             (testing target
               (let [out (with-out-str
                           (is (empty? (test-runner/find-tests {:only target}))))]
                 (is (re-find #"(?m)^Excluding directory " out))
                 (is (not (re-find #"(?m)^Looking for test namespaces in directory " out))))))))))))

(deftest find-tests-nil-prefilters-only-tags-with-path-boundary-exclusions-test
  (fs/with-temp-dir [root {:prefix "test-runner-nil-discovery"}]
    (let [tagged-ns     'metabase.test-runner-nil-discovery-tagged-test
          expected-test 'metabase.test-runner-nil-discovery-tagged-test/tagged-test
          excluded-dir  (fs/file root "src")
          sibling-dir   (fs/file root "src_extra")]
      (call-with-in-memory-test-namespaces!
       [{:ns-symbol tagged-ns
         :ns-meta   {:mb/app-db-migrations-test true}
         :test-name 'tagged-test}]
       (fn []
         (temp-file excluded-dir "excluded_tagged_test.clj"
                    "(ns ^:mb/app-db-migrations-test metabase.not-on-classpath-nil-excluded-test)\n")
         (temp-file sibling-dir "tagged_test.clj"
                    (format "(ns ^:mb/app-db-migrations-test %s)\n" tagged-ns))
         (temp-file sibling-dir "untagged_test.clj"
                    "(ns metabase.not-on-classpath-nil-untagged-test)\n")
         (temp-file sibling-dir "no_ns_form.clj"
                    "(def value 1)\n")
         (temp-file sibling-dir "syntax_error.clj"
                    "(ns metabase.broken\n")
         (dynamic-redefs/with-dynamic-fn-redefs [classpath/system-classpath (constantly [excluded-dir sibling-dir])]
           (testing "control: without :only-tags, nil discovery tries to load untagged namespaces in included dirs"
             (is (thrown? java.io.FileNotFoundException
                          (doall (test-runner/find-tests {:exclude-directories [nil (str excluded-dir)]})))))
           (testing "with :only-tags and no :only, excludes src, keeps src_extra, and pre-filters untagged files"
             (is (= #{expected-test}
                    (found-test-symbols {:only-tags           [:mb/app-db-migrations-test]
                                         :exclude-directories [nil (str excluded-dir)]}))))
           (testing "with :only-tags and no :only, partial :namespace-pattern does not match"
             (is (empty? (test-runner/find-tests {:only-tags           [:mb/app-db-migrations-test]
                                                  :namespace-pattern   #"nil-discovery-tagged"
                                                  :exclude-directories [nil (str excluded-dir)]}))))))))))

(deftest find-tests-unreadable-source-file-propagates-io-exception-test
  (fs/with-temp-dir [root {:prefix "test-runner-unreadable"}]
    (let [syntax-error-dir (fs/file root "syntax_error")
          unreadable-dir   (fs/file root "unreadable")
          unreadable-file  (temp-file unreadable-dir "unreadable_test.clj"
                                      "(ns metabase.unreadable-test)\n")]
      (temp-file syntax-error-dir "broken_test.clj" "(ns metabase.broken\n")
      (testing "reader syntax errors are still skipped cleanly"
        (is (empty? (test-runner/find-tests {:only (str syntax-error-dir)}))))
      (try
        (.setReadable unreadable-file false)
        (when-not (.canRead unreadable-file)
          (testing "unreadable source file propagates IOException during directory and single-file discovery"
            (is (thrown? java.io.IOException
                         (doall (test-runner/find-tests {:only (str unreadable-dir)}))))
            (is (thrown? java.io.IOException
                         (doall (test-runner/find-tests {:only (str unreadable-file)}))))))
        (finally
          (.setReadable unreadable-file true))))))

(deftest find-tests-does-not-eval-reader-macros-during-discovery-test
  (fs/with-temp-dir [root {:prefix "test-runner-read-eval"}]
    (let [marker-file (fs/file root "read_eval_triggered.txt")
          target-ns   'metabase.test-runner-read-eval-control-test
          target-test 'metabase.test-runner-read-eval-control-test/control-test
          eval-dir    (fs/file root "eval_dir")
          eval-file   (temp-file eval-dir "eval_test.clj"
                                 (format "#=(clojure.core/spit %s \"evaluated\")\n(ns metabase.eval-probe-test)\n"
                                         (pr-str (str marker-file))))]
      (call-with-in-memory-test-namespaces!
       [{:ns-symbol target-ns
         :ns-meta   {:mb/app-db-migrations-test true}
         :test-name 'control-test}]
       (fn []
         (temp-file eval-dir "control_test.clj"
                    (format "(ns ^:mb/app-db-migrations-test %s)\n" target-ns))
         (testing "directory discovery does not evaluate #=(...) in scanned or skipped files"
           (is (= #{target-test}
                  (found-test-symbols {:only                (str eval-dir)
                                       :only-tags           [:mb/app-db-migrations-test]
                                       :exclude-directories []})))
           (is (not (.exists marker-file))))
         (testing "single-file discovery does not evaluate #=(...)"
           (is (empty? (test-runner/find-tests {:only (str eval-file)})))
           (is (not (.exists marker-file)))))))))

(deftest find-tests-does-not-exclude-unix-directory-with-backslashes-as-gitlibs-test
  (when (= "/" File/separator)
    (fs/with-temp-dir [root {:prefix "test-runner-unix-bs"}]
      (let [target-ns     'metabase.test-runner-unix-bs-target-test
            expected-test 'metabase.test-runner-unix-bs-target-test/bs-test
            gitlibs-dir   (fs/file root ".gitlibs/libs/some-lib/test")
            backslash-dir (fs/file root "foo\\.gitlibs\\libs")]
        (call-with-in-memory-test-namespaces!
         [{:ns-symbol target-ns
           :ns-meta   {:mb/app-db-migrations-test true}
           :test-name 'bs-test}]
         (fn []
           (temp-file gitlibs-dir "gitlibs_test.clj"
                      (format "(ns ^:mb/app-db-migrations-test %s)\n" target-ns))
           (temp-file backslash-dir "bs_test.clj"
                      (format "(ns ^:mb/app-db-migrations-test %s)\n" target-ns))
           (testing "control: real .gitlibs/libs path components are excluded"
             (is (empty? (test-runner/find-tests {:only                (str gitlibs-dir)
                                                  :exclude-directories []}))))
           (testing "Unix path segment containing literal \\.gitlibs\\libs is not excluded"
             (is (= #{expected-test}
                    (found-test-symbols {:only                (str backslash-dir)
                                         :exclude-directories []})))
             (is (= #{expected-test}
                    (found-test-symbols {:only                (str backslash-dir)
                                         :only-tags           [:mb/app-db-migrations-test]
                                         :exclude-directories []}))))))))))

(deftest find-tests-directory-discovery-prints-via-println-test
  (fs/with-temp-dir [root {:prefix "test-runner-stdout"}]
    (let [excluded-dir (fs/file root "excluded")
          included-dir (fs/file root "included")
          gitlibs-root (fs/file root ".gitlibs/libs")
          gitlibs-dir  (fs/file root ".gitlibs/libs/foo/test")]
      (.mkdirs excluded-dir)
      (.mkdirs included-dir)
      (.mkdirs gitlibs-dir)
      (.mkdirs (fs/file root ".gitlibs/x"))
      (testing (str "excluded directory prints exact quoted 'Excluding directory' line to stdout "
                    "for bin/test-agent filtering")
        (let [out (with-out-str
                    (test-runner/find-tests {:only                (str excluded-dir)
                                             :exclude-directories [(str excluded-dir)]}))]
          (is (some #{(str "Excluding directory " (pr-str (str excluded-dir)))}
                    (str/split-lines out)))))
      (testing (str "included directory prints a bare 'Looking for test namespaces in directory' line "
                    "with and without :only-tags")
        (doseq [extra-options [{} {:only-tags [:mb/app-db-migrations-test]}]]
          (let [out (with-out-str
                      (test-runner/find-tests (merge {:only                (str included-dir)
                                                      :exclude-directories [(str excluded-dir)]}
                                                     extra-options)))]
            (is (re-find #"(?m)^Looking for test namespaces in directory " out)))))
      (testing ".gitlibs/libs (exact, child, and unnormalized) is excluded silently without printing discovery lines"
        (doseq [target [(str gitlibs-root)
                        (str gitlibs-dir)
                        (str root "/.gitlibs/x/../libs/foo/test")]]
          (testing target
            (let [out (with-out-str
                        (test-runner/find-tests {:only                target
                                                 :exclude-directories []}))]
              (is (not (re-find #"(?m)^Excluding directory " out)))
              (is (not (re-find #"(?m)^Looking for test namespaces in directory " out))))))))))

(defn- read-all-forms
  [text]
  (binding [reader/*read-eval*              false
            reader/*data-readers*           {}
            reader/*default-data-reader-fn* (fn [_tag value] value)
            reader/*alias-map*              identity]
    (let [pushback-reader (reader.types/string-push-back-reader text)
          eof             (Object.)
          read-options    {:eof eof, :read-cond :allow, :features #{:clj}}]
      (loop [forms []]
        (let [form (reader/read read-options pushback-reader)]
          (if (identical? form eof)
            forms
            (recur (conj forms form))))))))

(defn- comment-form?
  [form]
  (and (seq? form) (#{'comment 'clojure.core/comment} (first form))))

(defn- user-meta
  [form]
  (not-empty (dissoc (meta form) :line :column :end-line :end-column)))

(defn- active-forms
  [forms]
  (tree-seq (fn [form]
              (and (not (comment-form? form))
                   (or (coll? form) (some? (user-meta form)))))
            (fn [form]
              (when-not (comment-form? form)
                (remove comment-form?
                        (concat (when-let [form-meta (user-meta form)] [form-meta])
                                (when (coll? form)
                                  (if (map? form)
                                    (mapcat identity form)
                                    form))))))
            forms))

(defn- keyword-call-ci-tag
  [form]
  (when (and (seq? form)
             (#{'keyword 'clojure.core/keyword} (first form))
             (= 3 (count form))
             (= "mb" (second form))
             (string? (nth form 2)))
    (ci-only-tags-set (keyword "mb" (nth form 2)))))

(defn- form-ci-tags
  "All [[ci-only-tags]] referenced in non-comment read `forms`, including metadata and `(keyword \"mb\" ...)`."
  [forms]
  (into []
        (comp (keep (fn [form]
                      (or (ci-only-tags-set form)
                          (keyword-call-ci-tag form))))
              (distinct))
        (active-forms forms)))

(def ^:private dynamic-tag-form-heads
  #{'defmacro 'clojure.core/defmacro 'alter-meta! 'clojure.core/alter-meta!})

(defn- dynamic-tag-introducing-forms
  "Find `defmacro` or `alter-meta!` forms inside `forms` that reference any tag in [[ci-only-tags]]."
  [forms]
  (for [form  (active-forms forms)
        :when (and (seq? form)
                   (contains? dynamic-tag-form-heads (first form)))
        :let  [tags (form-ci-tags form)]
        :when (seq tags)]
    {:form (str (first form)), :tags tags}))

(defn- self-test-file?
  [^File file]
  (str/ends-with? (str/replace (.getPath file) "\\" "/")
                  "metabase/test/test_runner_test.clj"))

(defn- file-ci-tag-report
  [^File file]
  (let [text (slurp file)]
    (when (some #(str/includes? text %) ci-tag-names)
      (let [forms         (read-all-forms text)
            tags          (form-ci-tags forms)
            missing       (into [] (remove #(test-runner/text-has-only-tags? text [%])) tags)
            dynamic-forms (vec (dynamic-tag-introducing-forms forms))]
        {:file          file
         :tags          tags
         :missing       missing
         :dynamic-forms dynamic-forms
         :self-file?    (self-test-file? file)}))))

(defn- updated-tag-report
  [acc {:keys [file tags missing dynamic-forms self-file?]}]
  (cond-> acc
    (not self-file?)
    (update :tag-counts #(reduce (fn [counts tag] (update counts tag (fnil inc 0))) % tags))
    (seq missing)
    (update :violations conj {:file (str file), :reason :ci-tag-violation/missing-tag-text, :tags missing})
    (seq dynamic-forms)
    (update :violations conj {:file (str file), :reason :ci-tag-violation/dynamic-tag-form, :forms dynamic-forms})))

(defn- scan-files-for-ci-tag-violations
  "Scan Clojure source `files` and return `{:tag-counts {...} :violations [...]}`. Reports any file that references a
  tag in [[ci-only-tags]] without containing its literal text, or defines a `defmacro` or `alter-meta!` referencing
  one."
  [files]
  (reduce (fn [acc file]
            (if-let [report (file-ci-tag-report file)]
              (updated-tag-report acc report)
              acc))
          {:tag-counts {}, :violations []}
          files))

(defn- repo-test-directories
  []
  (let [drivers-dir (io/file "modules/drivers")]
    (filter #(.isDirectory ^File %)
            (concat [(io/file "test")
                     (io/file "enterprise/backend/test")]
                    (when (.isDirectory drivers-dir)
                      (for [^File driver-dir (.listFiles drivers-dir)
                            :when            (.isDirectory driver-dir)]
                        (io/file driver-dir "test")))))))

(deftest ^:parallel scan-files-for-ci-tag-violations-test
  (fs/with-temp-dir [directory {:prefix "test-runner-tag-guard"}]
    (let [valid-file                 (temp-file
                                      directory "valid_test.clj"
                                      (str "(ns ^:mb/app-db-migrations-test metabase.valid-test)\n"
                                           "(deftest ^:mb/driver-tests a-test)\n"))
          comment-only-file          (temp-file
                                      directory "comment_only_test.clj"
                                      (str "(ns metabase.comment-only-test)\n"
                                           "(comment (defmacro bad [test-name]\n"
                                           "           `(deftest ~(vary-meta test-name assoc\n"
                                           "                                 :mb/driver-tests true))))\n"
                                           "#_(alter-meta! *ns* assoc :mb/upload-tests true)\n"))
          namespaced-map-file        (temp-file
                                      directory "ns_map_test.clj"
                                      "(ns ^#:mb{:app-db-migrations-test true} metabase.ns-map-test)\n")
          keyword-call-file          (temp-file
                                      directory "kw_call_test.clj"
                                      "(ns metabase.kw-call-test)\n(def k (keyword \"mb\" \"upload-tests\"))\n")
          macro-file                 (temp-file
                                      directory "macro_helper.clj"
                                      (str "(ns metabase.macro-helper)\n"
                                           "(defmacro def-mig-test [test-name & body]\n"
                                           "  `(deftest ~(vary-meta test-name assoc\n"
                                           "                        :mb/app-db-migrations-test true)\n"
                                           "     ~@body))\n"))
          alter-meta-file            (temp-file
                                      directory "alter_meta_helper.clj"
                                      (str "(ns metabase.alter-meta-helper)\n"
                                           "(defn tag-ns! [] (alter-meta! *ns* assoc :mb/driver-tests true))\n"))
          uneval-namespaced-map-file (temp-file
                                      directory "uneval_ns_map_test.clj"
                                      "(ns ^#:mb{#_:x :driver-tests true} metabase.uneval-ns-map-test)\n")
          uneval-keyword-call-file   (temp-file
                                      directory "uneval_kw_call_test.clj"
                                      (str "(ns metabase.uneval-kw-call-test)\n"
                                           "(def k (#_x keyword \"mb\" \"upload-tests\"))\n"))
          eof-keyword-file           (temp-file
                                      directory "eof_keyword_test.clj"
                                      (str "(ns metabase.eof-keyword-test)\n"
                                           ":metabase.test.test-runner-test/eof\n"
                                           "::eof\n"
                                           "(defmacro hidden-driver-test [test-name & body]\n"
                                           "  `(deftest ~(vary-meta test-name assoc\n"
                                           "                        :mb/driver-tests true)\n"
                                           "     ~@body))\n"))]
      (testing "positive control: literal CI tags and commented-out forms pass with zero violations"
        (is (= {:tag-counts {:mb/app-db-migrations-test 1, :mb/driver-tests 1}
                :violations []}
               (scan-files-for-ci-tag-violations [valid-file comment-only-file]))))
      (testing "catches namespaced-map metadata (^#:mb{...}) lacking literal tag text"
        (is (=? {:violations [{:file   (str namespaced-map-file)
                               :reason :ci-tag-violation/missing-tag-text
                               :tags   [:mb/app-db-migrations-test]}]}
                (scan-files-for-ci-tag-violations [namespaced-map-file]))))
      (testing "catches (keyword \"mb\" ...) lacking literal tag text"
        (is (=? {:violations [{:file   (str keyword-call-file)
                               :reason :ci-tag-violation/missing-tag-text
                               :tags   [:mb/upload-tests]}]}
                (scan-files-for-ci-tag-violations [keyword-call-file]))))
      (testing "catches defmacro introducing a CI tag"
        (is (=? {:violations [{:file   (str macro-file)
                               :reason :ci-tag-violation/dynamic-tag-form
                               :forms  [{:form "defmacro", :tags [:mb/app-db-migrations-test]}]}]}
                (scan-files-for-ci-tag-violations [macro-file]))))
      (testing "catches alter-meta! introducing a CI tag"
        (is (=? {:violations [{:file   (str alter-meta-file)
                               :reason :ci-tag-violation/dynamic-tag-form
                               :forms  [{:form "alter-meta!", :tags [:mb/driver-tests]}]}]}
                (scan-files-for-ci-tag-violations [alter-meta-file]))))
      (testing "catches namespaced-map metadata and keyword calls containing #_ uneval forms"
        (is (=? {:violations [{:file   (str uneval-namespaced-map-file)
                               :reason :ci-tag-violation/missing-tag-text
                               :tags   [:mb/driver-tests]}]}
                (scan-files-for-ci-tag-violations [uneval-namespaced-map-file])))
        (is (=? {:violations [{:file   (str uneval-keyword-call-file)
                               :reason :ci-tag-violation/missing-tag-text
                               :tags   [:mb/upload-tests]}]}
                (scan-files-for-ci-tag-violations [uneval-keyword-call-file]))))
      (testing "top-level ::eof keyword does not truncate scanning"
        (is (=? {:violations [{:file   (str eof-keyword-file)
                               :reason :ci-tag-violation/dynamic-tag-form
                               :forms  [{:form "defmacro", :tags [:mb/driver-tests]}]}]}
                (scan-files-for-ci-tag-violations [eof-keyword-file])))))))

(deftest ^:parallel loaded-tagged-tests-have-tag-text-test
  (testing "Every test source file across all test directories with a CI tag must contain its literal tag text"
    (let [files                           (mapcat ns.find/find-sources-in-dir (repo-test-directories))
          {:keys [tag-counts violations]} (scan-files-for-ci-tag-violations files)]
      (testing "premise: whole-suite scan finds real test files for every CI tag"
        (doseq [tag ci-only-tags]
          (testing (str tag)
            (is (pos? (get tag-counts tag 0))))))
      (testing "no test file hides a CI tag behind namespaced-map metadata, keyword, defmacro, or alter-meta!"
        (is (= [] violations)))))
  (testing "Each loaded test with a CI tag must also have that text in its file"
    (doseq [the-ns       (all-ns)
            :let         [ns-tags (set (keys (meta the-ns)))]
            [_ test-var] (ns-interns the-ns)
            :when        (:test (meta test-var))
            :let         [tags (filter (into ns-tags (keys (meta test-var))) ci-only-tags)]
            :when        (seq tags)
            :let         [file (some-> (:file (meta test-var)) io/resource)]
            :when        file]
      (testing (str test-var)
        (is (test-runner/may-have-only-tags? file tags))))))
