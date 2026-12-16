(ns mage.docs-cli-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [mage.docs-cli :as docs-cli]
   [mage.shell :as shell]))

(set! *warn-on-reflection* true)

(defn- write-files!
  "Write `files`, a map of path to text, under `dir`."
  [dir files]
  (doseq [[path text] files]
    (let [file (fs/path dir path)]
      (fs/create-dirs (fs/parent file))
      (spit (str file) text))))

(defn- fake-sh
  "A [[mage.shell/sh]] stand-in that runs each command, except `npm pack some-package`, which packs the `package`
  folder in `source`, or throws when there is none."
  [source]
  (fn [opts & command]
    (let [run (partial shell/sh (assoc opts :quiet? true))]
      (if (= ["npm" "pack" "some-package"] (take 3 command))
        (if (fs/exists? (fs/path source "package"))
          (run "tar" "-czf" (str (fs/path (last command) "cli.tgz")) "-C" (str source) "package")
          (throw (ex-info "npm pack failed" {})))
        (apply run command)))))

(defn- copy!
  "Run [[docs-cli/copy!]] on a checkout holding `existing` docs, with a package holding `package` docs, or with a
  failing `npm pack` when `package` is nil. Returns the files in the docs folder afterward, and the message of the
  `:error`, if any."
  [existing package]
  (fs/with-temp-dir [dir {}]
    (let [checkout (str (fs/path dir "checkout"))
          target   (fs/path checkout docs-cli/target-dir)
          source   (fs/path dir "source")]
      (write-files! target existing)
      (write-files! (fs/path source "package" "dist" "docs") package)
      (let [error (try
                    (docs-cli/copy! (fake-sh source) checkout "some-package")
                    nil
                    (catch Exception e (ex-message e)))]
        {:error error
         :files (into {}
                      (for [file (fs/glob target "**")
                            :when (fs/regular-file? file)]
                        [(str (fs/relativize target file)) (slurp (str file))]))}))))

(deftest replaces-the-docs-test
  (testing "the docs are the package's, and a page the package dropped is gone"
    (is (= {:error nil
            :files {"start.md" "new", "guides/output.md" "guide"}}
           (copy! {"start.md" "old", "removed.md" "old"}
                  {"start.md" "new", "guides/output.md" "guide"})))))

(deftest package-without-reference-test
  (testing "a package with no landing page throws and leaves the docs as they are"
    (is (= {:error "some-package has no package/dist/docs/start.md"
            :files {"start.md" "old"}}
           (copy! {"start.md" "old"} {"index.md" "new"})))))

(deftest package-name-test
  (let [package-name #'docs-cli/package-name]
    (testing "an unset or blank env var means the latest release"
      (is (= "@metabase/cli@latest" (package-name nil)))
      (is (= "@metabase/cli@latest" (package-name ""))))
    (testing "a set env var names the package"
      (is (= "@metabase/cli@1.2.0" (package-name "@metabase/cli@1.2.0"))))))

(deftest failed-download-test
  (testing "a failed `npm pack` throws and leaves the docs as they are"
    (is (= {:error "npm pack failed"
            :files {"start.md" "old"}}
           (copy! {"start.md" "old"} nil)))))
