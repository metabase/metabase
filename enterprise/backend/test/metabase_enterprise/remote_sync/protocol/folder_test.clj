(ns metabase-enterprise.remote-sync.protocol.folder-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase-enterprise.remote-sync.protocol.folder :as folder]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu]
   [metabase.serialization.core :as serialization])
  (:import
   (java.io Closeable File)
   (java.net URI)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)
   (org.eclipse.jgit.api Git)))

(set! *warn-on-reflection* true)

(defn- do-with-folder!
  "Calls `f` with the `file://` URL of a new folder whose only file is `collections/a.yaml`, holding `content`."
  [content f]
  (let [dir  ^File (.toFile (Files/createTempDirectory "remote-sync-folder-test" (make-array FileAttribute 0)))
        file (io/file dir "collections" "a.yaml")]
    (try
      (io/make-parents file)
      (spit file content)
      (f (str "file://" (.getAbsolutePath dir)))
      (finally
        (run! #(io/delete-file % true) (reverse (file-seq dir)))))))

(defn- write!
  "Writes `content`, a string or bytes, to the file at `path` of the folder at `url`."
  [url path content]
  (let [file (io/file (io/file (URI. url)) path)]
    (io/make-parents file)
    (io/copy content file)))

(defn- version!
  "The version of the folder at `url`."
  [url]
  (remote-sync.tu/with-repository-settings [url]
    (with-open [repo (folder/repository)]
      (protocol/version repo nil))))

(deftest repository-keeps-creation-settings-test
  (do-with-folder!
   "a: 1\n"
   (fn [created-url]
     (do-with-folder!
      "a: 2\n"
      (fn [later-url]
        (is (not= (version! created-url) (version! later-url)))
        (with-open [^Closeable repo (remote-sync.tu/with-repository-settings [created-url]
                                      (folder/repository))]
          (testing "a repository reads the folder saved when it was created, after another folder is saved"
            (remote-sync.tu/with-repository-settings [later-url]
              (is (= (version! created-url) (protocol/version repo nil)))))))))))

(deftest gitignore-test
  (do-with-folder!
   "a: 1\n"
   (fn [url]
     (write! url ".gitignore" "*.log\n")
     (write! url "data_apps/app/.gitignore" "node_modules/\n")
     (write! url "data_apps/app/node_modules/x/index.js" "1")
     (write! url "data_apps/app/debug.log" "1")
     (let [before (version! url)]
       (testing "a change to a file that a .gitignore ignores, or to a file in a folder it ignores, keeps the version"
         (write! url "data_apps/app/node_modules/x/index.js" "2")
         (write! url "data_apps/app/debug.log" "2")
         (is (= before (version! url))))
       (testing "a change to another file changes the version"
         (write! url "data_apps/app/src/App.tsx" "app")
         (is (not= before (version! url))))))))

(deftest git-blob-ids-test
  (do-with-folder!
   "a: 1\n"
   (fn [url]
     (write! url "custom_viz_plugins/plugin/icon.bin" (byte-array [(unchecked-byte 0xff) 10]))
     (remote-sync.tu/with-repository-settings [url]
       (with-open [repo (folder/repository)]
         (testing "a file that is not UTF-8 has the id that git gives its bytes"
           (is (= "29e181ebb88626236ef10f2af5bc94781c8061f1"
                  (get (protocol/file-ids repo (protocol/version repo nil))
                       "custom_viz_plugins/plugin/icon.bin")))))))))

(deftest git-working-tree-test
  (do-with-folder!
   "a: 1\n"
   (fn [url]
     (let [top (io/file (URI. url))]
       (.close ^Git (.call (doto (Git/init) (.setDirectory top) (.setInitialBranch "main"))))
       (write! url ".git/info/exclude" "export/collections/excluded.yaml\n")
       (write! url "export/collections/a.yaml" "a: 1\n")
       (write! url "export/collections/excluded.yaml" "1")
       (let [export (str url "/export")
             before (version! export)]
         (testing "inside a git working tree, a change to a file that the repository excludes keeps the version"
           (write! url "export/collections/excluded.yaml" "2")
           (is (= before (version! export))))
         (testing "a change to another file changes the version"
           (write! url "export/collections/a.yaml" "a: 2\n")
           (is (not= before (version! export)))))))))

(deftest git-line-endings-test
  (do-with-folder!
   "a: 1\r\n"
   (fn [url]
     (let [crlf-id "f0a307cf36f0ab7dab231cf90bbf8537a5d31e95"
           ids     (fn []
                     (remote-sync.tu/with-repository-settings [url]
                       (with-open [repo (folder/repository)]
                         (let [ids (protocol/file-ids repo (protocol/version repo nil))]
                           [(get ids "collections/a.yaml")
                            (get (protocol/read-blobs repo [(get ids "collections/a.yaml")])
                                 (get ids "collections/a.yaml"))]))))]
       (testing "outside a git working tree, a file keeps its line endings"
         (is (= [crlf-id "a: 1\r\n"] (ids))))
       (with-open [^Git git (.call (doto (Git/init) (.setDirectory (io/file (URI. url))) (.setInitialBranch "main")))]
         (doto (.getConfig (.getRepository git))
           (.setString "core" nil "autocrlf" "true")
           (.save)))
       (testing "core.autocrlf does not change the bytes used by serialization/blob-id"
         (is (= [(serialization/blob-id "a: 1\r\n") "a: 1\r\n"] (ids))))
       (testing "attributes that request line-ending conversion do not change the content or its id"
         (write! url ".gitattributes" "*.yaml text eol=lf\n")
         (is (= [crlf-id "a: 1\r\n"] (ids))))))))
