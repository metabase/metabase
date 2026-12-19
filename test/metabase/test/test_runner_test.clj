(ns metabase.test.test-runner-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [clojure.tools.namespace.find :as ns.find]
   [metabase.test-runner :as test-runner]
   [rewrite-clj.node :as n]
   [rewrite-clj.parser :as r.parser])
  (:import
   (java.io File)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)))

(set! *warn-on-reflection* true)

(defn- delete-temp-tree
  [^File root]
  (when (.exists root)
    (doseq [^File f (reverse (file-seq root))]
      (.delete f))))

(defn- call-with-temp-dir
  [prefix f]
  (let [dir (.toFile (Files/createTempDirectory prefix (make-array FileAttribute 0)))]
    (try
      (f dir)
      (finally
        (delete-temp-tree dir)))))

(defn- temp-file
  ^File [^File dir rel-path content]
  (let [f (io/file dir rel-path)]
    (.mkdirs (.getParentFile f))
    (spit f content)
    f))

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

;; Not ^:parallel: `find-tests` invokes `clojure.core/require`, which is not thread-safe across concurrent tests.
(deftest find-tests-only-directory-prefilters-only-tags-test
  (call-with-temp-dir
   "test-runner-only-tags"
   (fn [dir]
     (let [expected-test 'metabase.app-db.force-migration-test/force-migration-test
           _tagged-file  (temp-file dir "tagged_test.clj"
                                    "(ns ^:mb/app-db-migrations-test metabase.app-db.force-migration-test)\n")
           ;; Names a namespace not on the classpath, so attempting to load it throws FileNotFoundException.
           _untagged     (temp-file dir "untagged_test.clj"
                                    "(ns metabase.not-on-classpath-untagged-test)\n")]
       (testing "control: without :only-tags, an untagged namespace in :only directory is loaded"
         (is (thrown? java.io.FileNotFoundException
                      (doall (test-runner/find-tests {:only (str dir)})))))
       (testing ":only directory string skips files lacking the text of :only-tags and returns the exact tagged test vars"
         (is (= #{expected-test}
                (set (map symbol (test-runner/find-tests {:only      (str dir)
                                                          :only-tags [:mb/app-db-migrations-test]}))))))
       (testing ":only java.io.File directory skips files lacking the text of :only-tags"
         (is (= #{expected-test}
                (set (map symbol (test-runner/find-tests {:only      dir
                                                          :only-tags [:mb/app-db-migrations-test]}))))))
       (testing ":only collection of directories skips files lacking the text of :only-tags"
         (is (= #{expected-test}
                (set (map symbol (test-runner/find-tests {:only      [(str dir)]
                                                          :only-tags [:mb/app-db-migrations-test]}))))))
       (testing ":only directory skips files that only contain a subset of multiple :only-tags"
         (is (empty? (test-runner/find-tests {:only      (str dir)
                                              :only-tags [:mb/app-db-migrations-test :mb/upload-tests]}))))))))

(deftest find-tests-single-file-bypasses-tag-text-prefilter-and-respects-filters-test
  (call-with-temp-dir
   "test-runner-single-file"
   (fn [root]
     (let [expected-test        'metabase.app-db.force-migration-test/force-migration-test
           excluded-dir         (io/file root "src")
           sibling-dir          (io/file root "src_extra")
           ;; File has NO tag text, yet names a real namespace whose metadata carries ^:mb/app-db-migrations-test
           ;; (simulating a macro-generated tag without literal tag text in the file).
           macro-tagged-file    (temp-file sibling-dir "macro_tagged_test.clj"
                                           "(ns metabase.app-db.force-migration-test)\n")
           ;; Real namespace without ^:mb/app-db-migrations-test metadata (negative control).
           untagged-real-file   (temp-file sibling-dir "untagged_real_test.clj"
                                           "(ns metabase.test.test-runner-test)\n")
           ;; File inside an excluded directory naming a non-existent ns (throws if loaded).
           excluded-single-file (temp-file excluded-dir "excluded_single_test.clj"
                                           "(ns ^:mb/app-db-migrations-test metabase.not-on-classpath-excluded-single-test)\n")
           ;; File whose namespace does not match default :namespace-pattern (throws if loaded).
           non-matching-ns-file (temp-file sibling-dir "other_ns_test.clj"
                                           "(ns other.not-on-classpath-test)\n")]
       (testing "control: directory mode skips a file lacking literal tag text"
         (is (empty? (test-runner/find-tests {:only                (str sibling-dir)
                                              :only-tags           [:mb/app-db-migrations-test]
                                              :exclude-directories [(str excluded-dir)]}))))
       (testing "explicit single file with :only-tags bypasses text pre-filtering so macro-tagged tests still run"
         (is (= #{expected-test}
                (set (map symbol (test-runner/find-tests {:only                (str macro-tagged-file)
                                                          :only-tags           [:mb/app-db-migrations-test]
                                                          :exclude-directories [(str excluded-dir)]}))))))
       (testing "explicit single file still applies real Hawk :only-tags metadata filtering"
         (is (empty? (test-runner/find-tests {:only                (str untagged-real-file)
                                              :only-tags           [:mb/app-db-migrations-test]
                                              :exclude-directories [(str excluded-dir)]}))))
       (testing "explicit single file inside an excluded directory is excluded (including unnormalized paths)"
         (is (empty? (test-runner/find-tests {:only                (str excluded-single-file)
                                              :exclude-directories [(str excluded-dir)]})))
         (is (empty? (test-runner/find-tests {:only                (str excluded-dir "/./excluded_single_test.clj")
                                              :exclude-directories [(str excluded-dir)]})))
         (is (empty? (test-runner/find-tests {:only                (str sibling-dir "/../src/excluded_single_test.clj")
                                              :exclude-directories [(str excluded-dir)]}))))
       (testing "explicit single file respects :namespace-pattern"
         (is (empty? (test-runner/find-tests {:only                (str non-matching-ns-file)
                                              :exclude-directories [(str excluded-dir)]})))
         (is (empty? (test-runner/find-tests {:only                (str macro-tagged-file)
                                              :namespace-pattern   #"^metabase\.other\..*"
                                              :exclude-directories [(str excluded-dir)]})))
         (testing "control: matching :namespace-pattern loads the single file"
           (is (= #{expected-test}
                  (set (map symbol (test-runner/find-tests {:only                (str macro-tagged-file)
                                                            :only-tags           [:mb/app-db-migrations-test]
                                                            :namespace-pattern   #"^metabase\.app-db\..*"
                                                            :exclude-directories [(str excluded-dir)]})))))))))))

(deftest find-tests-excluded-directory-boundaries-and-normalization-test
  (call-with-temp-dir
   "test-runner-excluded-dirs"
   (fn [root]
     (let [expected-test   'metabase.app-db.force-migration-test/force-migration-test
           excluded-dir    (io/file root "src")
           sibling-dir     (io/file root "src_extra")
           gitlibs-dir     (io/file root ".gitlibs/libs/some-lib/test")
           not-gitlibs-dir (io/file root ".gitlibs/libs_extra/test")]
       ;; Broken namespaces in excluded dirs throw FileNotFoundException if ever loaded.
       (temp-file excluded-dir "excluded_test.clj"
                  "(ns ^:mb/app-db-migrations-test metabase.not-on-classpath-in-excluded-dir-test)\n")
       (temp-file gitlibs-dir "gitlibs_test.clj"
                  "(ns ^:mb/app-db-migrations-test metabase.not-on-classpath-in-gitlibs-test)\n")
       ;; Valid tagged test in prefix-colliding sibling directories.
       (temp-file sibling-dir "sibling_test.clj"
                  "(ns ^:mb/app-db-migrations-test metabase.app-db.force-migration-test)\n")
       (temp-file not-gitlibs-dir "libs_extra_test.clj"
                  "(ns ^:mb/app-db-migrations-test metabase.app-db.force-migration-test)\n")

       (testing "excluded directory is skipped with exact, trailing-dot, and parent-segment paths"
         (doseq [target [(str excluded-dir)
                         (str excluded-dir "/.")
                         (str sibling-dir "/../src")]]
           (testing target
             (is (empty? (test-runner/find-tests {:only                target
                                                  :exclude-directories [(str excluded-dir)]})))
             (is (empty? (test-runner/find-tests {:only                target
                                                  :only-tags           [:mb/app-db-migrations-test]
                                                  :exclude-directories [(str excluded-dir)]}))))))

       (testing "sibling directory sharing a string prefix (src_extra vs src) is NOT excluded"
         (is (= #{expected-test}
                (set (map symbol (test-runner/find-tests {:only                (str sibling-dir)
                                                          :exclude-directories [(str excluded-dir)]})))))
         (is (= #{expected-test}
                (set (map symbol (test-runner/find-tests {:only                (str sibling-dir)
                                                          :only-tags           [:mb/app-db-migrations-test]
                                                          :exclude-directories [(str excluded-dir)]}))))))

       (testing "scanning a parent directory skips nested excluded subdirectories while discovering sibling directories"
         (is (= #{expected-test}
                (set (map symbol (test-runner/find-tests {:only                (str root)
                                                          :exclude-directories [(str excluded-dir)
                                                                                (str not-gitlibs-dir)]})))))
         (is (= #{expected-test}
                (set (map symbol (test-runner/find-tests {:only                (str root)
                                                          :only-tags           [:mb/app-db-migrations-test]
                                                          :exclude-directories [(str excluded-dir)
                                                                                (str not-gitlibs-dir)]}))))))

       (testing ".gitlibs/libs is excluded while .gitlibs/libs_extra is NOT excluded"
         (is (empty? (test-runner/find-tests {:only                (str gitlibs-dir)
                                              :exclude-directories []})))
         (is (= #{expected-test}
                (set (map symbol (test-runner/find-tests {:only                (str not-gitlibs-dir)
                                                          :exclude-directories []}))))))

       (testing "default relative :exclude-directories excludes ./test_config and absolute test_config paths"
         (doseq [target ["./test_config"
                         (.getAbsolutePath (io/file "test_config"))]]
           (testing target
             (let [out (with-out-str
                         (is (empty? (test-runner/find-tests {:only target}))))]
               (is (re-find #"(?m)^Excluding directory " out))
               (is (not (re-find #"(?m)^Looking for test namespaces in directory " out)))))))))))

(deftest find-tests-directory-discovery-prints-via-println-test
  (call-with-temp-dir
   "test-runner-stdout"
   (fn [root]
     (let [excluded-dir (io/file root "excluded")
           included-dir (io/file root "included")
           gitlibs-dir  (io/file root ".gitlibs/libs/foo/test")]
       (.mkdirs excluded-dir)
       (.mkdirs included-dir)
       (.mkdirs gitlibs-dir)
       (testing "excluded directory prints a bare 'Excluding directory' line to stdout for bin/test-agent filtering"
         (let [out (with-out-str
                     (test-runner/find-tests {:only                (str excluded-dir)
                                              :exclude-directories [(str excluded-dir)]}))]
           (is (re-find #"(?m)^Excluding directory " out))))
       (testing "included directory prints a bare 'Looking for test namespaces in directory' line to stdout"
         (let [out (with-out-str
                     (test-runner/find-tests {:only                (str included-dir)
                                              :exclude-directories [(str excluded-dir)]}))]
           (is (re-find #"(?m)^Looking for test namespaces in directory " out))))
       (testing ".gitlibs/libs is excluded silently without printing 'Excluding directory'"
         (let [out (with-out-str
                     (test-runner/find-tests {:only                (str gitlibs-dir)
                                              :exclude-directories []}))]
           (is (not (re-find #"(?m)^Excluding directory " out)))
           (is (not (re-find #"(?m)^Looking for test namespaces in directory " out)))))))))

(defn- comment-form?
  [node]
  (and (= (n/tag node) :list)
       (let [head (first (remove n/whitespace-or-comment? (n/children node)))]
         (and head
              (= (n/tag head) :token)
              (= "comment" (n/string head))))))

(defn- extract-ci-tags-from-node
  "Return all `ci-only-tags` referenced anywhere inside non-comment AST `node`, including reader-expanded
  namespaced maps (`#:mb{:driver-tests true}`) and `(keyword \"mb\" \"...\")` calls."
  [node]
  (let [t (n/tag node)]
    (cond
      (or (#{:whitespace :newline :comma :comment :uneval} t)
          (comment-form? node))
      nil

      (= t :token)
      (let [v (try (n/sexpr node) (catch Exception _ nil))]
        (when (ci-only-tags-set v)
          [v]))

      (= t :namespaced-map)
      (let [[qualifier-node map-node] (remove n/whitespace-or-comment? (n/children node))
            own (when (and qualifier-node
                           map-node
                           (= (n/tag qualifier-node) :map-qualifier)
                           (= (n/string qualifier-node) ":mb")
                           (= (n/tag map-node) :map))
                  (for [k     (take-nth 2 (remove n/whitespace-or-comment? (n/children map-node)))
                        :let  [v (try (n/sexpr k) (catch Exception _ nil))]
                        :when (and (keyword? v)
                                   (nil? (namespace v))
                                   (ci-only-tags-set (keyword "mb" (name v))))]
                    (keyword "mb" (name v))))]
        (concat own (when map-node (extract-ci-tags-from-node map-node))))

      (n/inner? node)
      (let [children (remove n/whitespace-or-comment? (n/children node))
            kw-call  (when (= t :list)
                       (let [head (first children)]
                         (when (and head
                                    (= (n/tag head) :token)
                                    (#{"keyword" "clojure.core/keyword"} (n/string head))
                                    (= 3 (count children)))
                           (let [ns-arg   (try (n/sexpr (second children)) (catch Exception _ nil))
                                 name-arg (try (n/sexpr (nth children 2)) (catch Exception _ nil))]
                             (when (and (= ns-arg "mb")
                                        (string? name-arg)
                                        (ci-only-tags-set (keyword "mb" name-arg)))
                               [(keyword "mb" name-arg)])))))]
        (concat kw-call (mapcat extract-ci-tags-from-node children)))

      :else
      nil)))

(defn- dynamic-tag-introducing-forms
  "Find `defmacro` or `alter-meta!` forms inside `node` that reference any tag in `ci-only-tags`. Such forms would
  attach CI tags to caller tests whose files lack the literal tag text."
  [node]
  (when-not (or (#{:whitespace :newline :comma :comment :uneval} (n/tag node))
                (comment-form? node))
    (when (n/inner? node)
      (let [children (remove n/whitespace-or-comment? (n/children node))
            head     (when (= (n/tag node) :list) (first children))
            head-str (when (and head (= (n/tag head) :token)) (n/string head))]
        (if (#{"defmacro" "clojure.core/defmacro" "alter-meta!" "clojure.core/alter-meta!"} head-str)
          (when-let [tags (seq (distinct (extract-ci-tags-from-node node)))]
            [{:form head-str, :tags (vec tags)}])
          (mapcat dynamic-tag-introducing-forms children))))))

(defn- scan-files-for-ci-tag-violations
  "Scan Clojure source `files` independently of `(all-ns)` and return `{:tag-counts {...} :violations [...]}`.
  Reports any file that references a CI tag without containing its literal text (e.g. `#:mb{:driver-tests true}` or
  `(keyword \"mb\" \"driver-tests\")`), or defines a `defmacro`/`alter-meta!` referencing a CI tag."
  [files]
  (reduce (fn [acc ^File file]
            (let [text (slurp file)]
              (if-not (some #(str/includes? text %) ci-tag-names)
                acc
                (let [tree        (r.parser/parse-file-all file)
                      tags        (vec (distinct (extract-ci-tags-from-node tree)))
                      missing     (when (seq tags)
                                    (vec (remove #(test-runner/may-have-only-tags? file [%]) tags)))
                      dyn-forms   (vec (dynamic-tag-introducing-forms tree))
                      self-file?  (str/ends-with? (str/replace (.getPath file) "\\" "/")
                                                  "metabase/test/test_runner_test.clj")]
                  (cond-> acc
                    (not self-file?)
                    (update :tag-counts #(reduce (fn [m tag] (update m tag (fnil inc 0))) % tags))

                    (seq missing)
                    (update :violations conj {:file (str file), :reason :missing-tag-text, :tags missing})

                    (seq dyn-forms)
                    (update :violations conj {:file (str file), :reason :dynamic-tag-form, :forms dyn-forms}))))))
          {:tag-counts {}, :violations []}
          files))

(defn- repo-test-directories
  []
  (let [drivers-dir (io/file "modules/drivers")]
    (filter #(.isDirectory ^File %)
            (concat [(io/file "test")
                     (io/file "enterprise/backend/test")]
                    (when (.isDirectory drivers-dir)
                      (for [^File d (.listFiles drivers-dir)
                            :when   (.isDirectory d)]
                        (io/file d "test")))))))

(deftest ^:parallel scan-files-for-ci-tag-violations-test
  (call-with-temp-dir
   "test-runner-tag-guard"
   (fn [dir]
     (let [valid-file        (temp-file dir "valid_test.clj"
                                        "(ns ^:mb/app-db-migrations-test metabase.valid-test)\n(deftest ^:mb/driver-tests a-test)\n")
           comment-only-file (temp-file dir "comment_only_test.clj"
                                        "(ns metabase.comment-only-test)\n(comment (defmacro bad [n] `(deftest ^:mb/driver-tests ~n)))\n#_(alter-meta! *ns* assoc :mb/upload-tests true)\n")
           ns-map-file       (temp-file dir "ns_map_test.clj"
                                        "(ns ^#:mb{:app-db-migrations-test true} metabase.ns-map-test)\n")
           kw-call-file      (temp-file dir "kw_call_test.clj"
                                        "(ns metabase.kw-call-test)\n(def k (keyword \"mb\" \"upload-tests\"))\n")
           macro-file        (temp-file dir "macro_helper.clj"
                                        "(ns metabase.macro-helper)\n(defmacro def-mig-test [n & body] `(deftest ^:mb/app-db-migrations-test ~n ~@body))\n")
           alter-meta-file   (temp-file dir "alter_meta_helper.clj"
                                        "(ns metabase.alter-meta-helper)\n(defn tag-ns! [] (alter-meta! *ns* assoc :mb/driver-tests true))\n")]
       (testing "positive control: literal CI tags and commented-out forms pass with zero violations"
         (is (= {:tag-counts {:mb/app-db-migrations-test 1, :mb/driver-tests 1}
                 :violations []}
                (scan-files-for-ci-tag-violations [valid-file comment-only-file]))))
       (testing "catches namespaced-map metadata (^#:mb{...}) lacking literal tag text"
         (is (=? {:violations [{:file   (str ns-map-file)
                                :reason :missing-tag-text
                                :tags   [:mb/app-db-migrations-test]}]}
                 (scan-files-for-ci-tag-violations [ns-map-file]))))
       (testing "catches (keyword \"mb\" ...) lacking literal tag text"
         (is (=? {:violations [{:file   (str kw-call-file)
                                :reason :missing-tag-text
                                :tags   [:mb/upload-tests]}]}
                 (scan-files-for-ci-tag-violations [kw-call-file]))))
       (testing "catches defmacro introducing a CI tag"
         (is (=? {:violations [{:file   (str macro-file)
                                :reason :dynamic-tag-form
                                :forms  [{:form "defmacro", :tags [:mb/app-db-migrations-test]}]}]}
                 (scan-files-for-ci-tag-violations [macro-file]))))
       (testing "catches alter-meta! introducing a CI tag"
         (is (=? {:violations [{:file   (str alter-meta-file)
                                :reason :dynamic-tag-form
                                :forms  [{:form "alter-meta!", :tags [:mb/driver-tests]}]}]}
                 (scan-files-for-ci-tag-violations [alter-meta-file]))))))))

(deftest ^:parallel loaded-tagged-tests-have-tag-text-test
  (testing "Every test source file across all test directories with a CI tag must contain its literal tag text"
    (let [files                        (mapcat ns.find/find-sources-in-dir (repo-test-directories))
          {:keys [tag-counts violations]} (scan-files-for-ci-tag-violations files)]
      (testing "premise: whole-suite scan finds real test files for every CI tag independently of (all-ns)"
        (doseq [tag ci-only-tags]
          (testing (str tag)
            (is (pos? (get tag-counts tag 0))))))
      (testing "no test file hides a CI tag behind namespaced-map metadata, keyword construction, defmacro, or alter-meta!"
        (is (= [] violations)))))
  (testing "Each loaded test with a CI tag must also have that text in its file"
    (doseq [the-ns (all-ns)
            :let   [ns-tags (set (keys (meta the-ns)))]
            [_ v]  (ns-interns the-ns)
            :when  (:test (meta v))
            :let   [tags (filter (into ns-tags (keys (meta v))) ci-only-tags)]
            :when  (seq tags)
            :let   [file (some-> (:file (meta v)) io/resource)]
            :when  file]
      (testing (str v)
        (is (test-runner/may-have-only-tags? file tags))))))
