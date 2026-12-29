(ns metabase.util.files-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer :all]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.files :as u.files])
  (:import
   (com.google.common.jimfs Configuration Jimfs)
   (java.io File FileOutputStream)
   (java.net URI URL URLClassLoader)
   (java.nio.file ClosedFileSystemException FileSystem Files Path)
   (java.util.zip ZipEntry ZipOutputStream)))

(set! *warn-on-reflection* true)

(deftest is-regular-file-test
  (mt/with-temp-file [file "temp-file"]
    (testing (format "file = %s" (pr-str file))
      (spit file "abc")
      (is (u.files/regular-file? (u.files/get-path file)))))
  (mt/with-temp-dir [dir "temp-dir"]
    (testing (format "dir = %s" (pr-str dir))
      (let [file-in-dir (str (u.files/get-path dir "file"))]
        (testing (format "file = %s" (pr-str file-in-dir))
          (spit file-in-dir "abc")        ; create a file in the dir to make sure it exists
          (is (u.files/regular-file? (u.files/get-path file-in-dir))))))
    (is (not (u.files/regular-file? (u.files/get-path dir))))))

(defn- write-test-zip!
  "Write a minimal zip file at `path` containing a single entry, `hello.txt` by default, with content `hi`."
  [^String path & [entry-name]]
  (with-open [zos (ZipOutputStream. (FileOutputStream. path))]
    (.putNextEntry zos (ZipEntry. (str (or entry-name "hello.txt"))))
    (.write zos (.getBytes "hi"))
    (.closeEntry zos)))

(defn- read-hello [^FileSystem fs]
  (Files/readString (.getPath fs "/hello.txt" (u/varargs String))))

(deftest nio-fs-bypasses-uri-cache-test
  (testing "nio-fs returns independent filesystems for the same zip — closing one cannot kill another"
    (mt/with-temp-file [zip-path]
      (write-test-zip! zip-path)
      (with-open [fs1 (u.files/nio-fs zip-path)
                  fs2 (u.files/nio-fs zip-path)]
        ;; Both filesystems read the entry — distinguishes Path-based (works) from URI-based (would throw
        ;; FileSystemAlreadyExistsException on the second open since the cache entry would still be live).
        (is (= "hi" (read-hello fs1)))
        (is (= "hi" (read-hello fs2)))
        ;; Closing fs1 must not affect fs2.
        (.close fs1)
        (is (thrown? ClosedFileSystemException (read-hello fs1)))
        (is (= "hi" (read-hello fs2))))
      ;; Subsequent opens still work after previous instance closes — not in a permanently-broken state.
      (with-open [fs (u.files/nio-fs zip-path)]
        (is (= "hi" (read-hello fs)))))))

(deftest ^:parallel overlapping-readers-of-a-jar-resource-test
  (testing "each reader of a jar resource gets its own filesystem, so the first to close does not close the other's"
    (mt/with-temp-file [jar-path "files test resource.jar"]
      (with-open [zos (ZipOutputStream. (FileOutputStream. ^String jar-path))]
        ;; A class loader finds a folder of a jar only when the jar has an entry for the folder.
        (.putNextEntry zos (ZipEntry. "files-test-resource/"))
        (.closeEntry zos)
        (.putNextEntry zos (ZipEntry. "files-test-resource/hello.txt"))
        (.write zos (.getBytes "hi"))
        (.closeEntry zos))
      (let [before (.getContextClassLoader (Thread/currentThread))
            loader (URLClassLoader. (into-array URL [(.toURL (.toURI (File. ^String jar-path)))]) before)
            read   (fn [^Path dir] (Files/readString (.resolve dir "hello.txt")))]
        (try
          (.setContextClassLoader (Thread/currentThread) loader)
          (u.files/with-open-path-to-resource [outer "files-test-resource"]
            (is (= "hi" (u.files/with-open-path-to-resource [inner "files-test-resource"]
                          (read inner))))
            (is (= "hi" (read outer))
                "the inner reader closed only its own filesystem"))
          (finally
            (.setContextClassLoader (Thread/currentThread) before)))))))

(deftest ^:parallel code-location->path-test
  (testing "%-escapes decode to native paths"
    (is (= "/tmp/jar location/x.jar"
           (#'u.files/code-location->path (URI. "file:/tmp/jar%20location/x.jar")))))
  (testing "windows-semantics filesystems yield drive-letter native form (#81733)"
    (with-open [fs (Jimfs/newFileSystem (Configuration/windows))]
      (let [uri (.toUri (.getPath fs "C:\\jar location\\x.jar" (u/varargs String)))]
        (is (= "C:\\jar location\\x.jar"
               (#'u.files/code-location->path uri)))))))

(defn- do-with-context-class-loader
  "Run `thunk` with the context class loader set to a loader with no parent on `jars`, in that order."
  [jars thunk]
  (let [thread (Thread/currentThread)
        loader (.getContextClassLoader thread)]
    ;; No parent, so resources come from `jars` and not from the resources directory of the test run.
    (with-open [jars-loader (URLClassLoader. (into-array URL (for [jar jars] (.toURL (.toUri (u.files/get-path jar)))))
                                             nil)]
      (try
        (.setContextClassLoader thread jars-loader)
        (thunk)
        (finally
          (.setContextClassLoader thread loader))))))

(deftest get-jar-path-test
  (let [root (fs/create-temp-dir)]
    (try
      (let [dir     (str (fs/create-dir (fs/path root "jar location")))
            jar     (str (u.files/get-path dir "app.jar"))
            foreign (str (u.files/get-path dir "foreign.jar"))]
        (write-test-zip! jar "metabase/.keep-me")
        (write-test-zip! foreign ".keep-me")
        (testing "the jar's path is where the class loader reads the jar's resources, not the code source of a class"
          (do-with-context-class-loader [jar] #(is (= jar (u.files/get-jar-path)))))
        (testing "a jar with a `.keep-me` of its own, first on the classpath, is not taken for the Metabase jar"
          (do-with-context-class-loader [foreign jar] #(is (= jar (u.files/get-jar-path))))))
      (finally
        (fs/delete-tree root)))))

(deftest ^:parallel running-from-jar?-test
  (testing "from source the sentinel is a file in `resources/`, not a jar entry"
    (is (false? (u.files/running-from-jar?)))))

(deftest ^:parallel jar-holding-test
  (let [jar (u.files/get-path (System/getProperty "java.io.tmpdir") "jar location" "app.jar")
        dir (u.files/get-path (System/getProperty "java.io.tmpdir") "wow!" "classes")]
    (testing "a resource in a jar gives the jar's native path"
      (is (= (str jar)
             (u.files/jar-holding (.toURL (URI. (str "jar:" (.toUri jar) "!/metabase/.keep-me")))))))
    (testing "a real file gives nil, even under a directory whose name ends in `!`"
      (is (nil? (u.files/jar-holding (.toURL (.toUri (.resolve dir "metabase/.keep-me"))))))))
  (testing "a resource in a jar that is not a local file gives nil"
    (is (nil? (u.files/jar-holding (.toURL (URI. "jar:https://example.com/app.jar!/metabase/.keep-me"))))))
  (testing "no resource gives nil"
    (is (nil? (u.files/jar-holding nil)))))
