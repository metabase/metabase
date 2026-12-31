(ns metabase-enterprise.remote-sync.protocol.git-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase-enterprise.remote-sync.protocol.git :as git]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu])
  (:import
   (java.io Closeable File)
   (org.eclipse.jgit.api Git)
   (org.eclipse.jgit.lib StoredConfig)))

(set! *warn-on-reflection* true)

(deftest branches-and-versions-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-repository-settings [url]
      (with-open [repo (doto (git/repository) protocol/fetch!)]
        (testing "the repository has one branch, which is its default branch"
          (is (= ["main"] (protocol/branches repo)))
          (is (= "main" (protocol/default-branch repo))))
        (testing "the version of a branch is known, and a missing branch has none"
          (is (protocol/has-version? repo (protocol/version repo "main")))
          (is (nil? (protocol/version repo "missing"))))
        (testing "an unknown version is not known"
          (is (not (protocol/has-version? repo "0123456789abcdef0123456789abcdef01234567"))))))))

(deftest commit-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-repository-settings [url]
      (with-open [repo (doto (git/repository) protocol/fetch!)]
        (let [parent  (protocol/version repo "main")
              version (protocol/commit! repo "main" parent {"a/b.yaml" "b: 1\n" "c.yaml" "c: 2\n"} "Add files")]
          (testing "a commit adds files on top of its parent and pushes them"
            (is (= version (remote-sync.tu/tip! url "main")))
            (let [ids (protocol/file-ids repo version)]
              (is (= #{"README.md" "a/b.yaml" "c.yaml"} (set (keys ids))))
              (is (= {(ids "a/b.yaml") "b: 1\n"} (protocol/read-blobs repo [(ids "a/b.yaml")])))))
          (testing "files with the same content have the same id"
            (let [next-version (protocol/commit! repo "main" version {"d.yaml" "b: 1\n"} "Copy a file")
                  ids          (protocol/file-ids repo next-version)]
              (is (= (ids "a/b.yaml") (ids "d.yaml")))
              (testing "and a nil content deletes a file"
                (let [last-version (protocol/commit! repo "main" next-version {"c.yaml" nil "d.yaml" nil} "Delete files")]
                  (is (= #{"README.md" "a/b.yaml"} (set (keys (protocol/file-ids repo last-version)))))))))
          (testing "a commit on top of a version that is no longer the tip of the branch is refused"
            (is (thrown? Exception (protocol/commit! repo "main" version {"d.yaml" "d: 3\n"} "Stale commit")))))))))

(deftest create-branch-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-repository-settings [url]
      (with-open [repo (doto (git/repository) protocol/fetch!)]
        (let [version (protocol/version repo "main")]
          (protocol/create-branch! repo "feature" version)
          (testing "a new branch starts at the version it was created at"
            (is (= ["feature" "main"] (protocol/branches repo)))
            (is (= version (remote-sync.tu/tip! url "feature")))))))))

(deftest repository-keeps-creation-settings-test
  (remote-sync.tu/with-repository [created-url]
    (remote-sync.tu/with-repository [later-url]
      (remote-sync.tu/with-repository-settings [later-url]
        (with-open [repo (doto (git/repository) protocol/fetch!)]
          (protocol/create-branch! repo "later" (protocol/version repo "main"))))
      (with-open [^Closeable repo (remote-sync.tu/with-repository-settings [created-url]
                                    (git/repository))]
        (testing "a repository reaches the remote saved when it was created, after another remote is saved"
          (remote-sync.tu/with-repository-settings [later-url]
            (protocol/fetch! repo)
            (is (= ["main"] (protocol/branches repo)))))))))

(defn- clone-dir
  "The directory the clone of the repository at `url` lives in."
  ^File [url]
  (remote-sync.tu/with-repository-settings [url]
    (with-open [repo (git/repository)]
      (.getDirectory (.getRepository ^Git @(:git repo))))))

(defn- branches!
  "The branches of the repository at `url`, fetched."
  [url]
  (remote-sync.tu/with-repository-settings [url]
    (with-open [repo (doto (git/repository) protocol/fetch!)]
      (protocol/branches repo))))

(deftest open-damaged-clone-test
  (remote-sync.tu/with-repository [url]
    (testing "a healthy clone reads the branches"
      (is (= ["main"] (branches! url))))
    (testing "a clone without an origin remote is cloned again"
      (remote-sync.tu/with-repository-settings [url]
        (with-open [repo (git/repository)]
          (let [config (.getConfig (.getRepository ^Git @(:git repo)))]
            (.unsetSection config "remote" "origin")
            (.save ^StoredConfig config))))
      (is (= ["main"] (branches! url))))
    (testing "an empty clone directory is cloned again"
      (let [dir (clone-dir url)]
        (run! io/delete-file (reverse (rest (file-seq dir)))))
      (is (= ["main"] (branches! url))))))

(deftest open-at-the-same-time-test
  (testing "repositories that are first reached at the same time share one whole clone"
    (dotimes [_ 5]
      (remote-sync.tu/with-repository [url]
        (run! io/delete-file (reverse (file-seq (clone-dir url))))
        (remote-sync.tu/with-repository-settings [url]
          (let [start (promise)
                reads (mapv (fn [_]
                              (let [repo (git/repository)]
                                (future
                                  (with-open [repo repo]
                                    @start
                                    (try
                                      (protocol/fetch! repo)
                                      (protocol/branches repo)
                                      (catch Exception e
                                        (ex-message e)))))))
                            (range 8))]
            (deliver start true)
            (is (= (repeat 8 ["main"])
                   (mapv #(deref % 30000 :timeout) reads)))))))))
