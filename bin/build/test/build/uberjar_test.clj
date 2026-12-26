(ns build.uberjar-test
  (:require
   [build.uber :as uber]
   [build.uberjar :as uberjar]
   [clojure.test :refer [deftest is testing]]))

(set! *warn-on-reflection* true)

(def ^:private basis
  "EE basis — includes all drivers, which is where the worst conflicts live."
  (delay (#'uberjar/create-basis :ee)))

(defn- conflicting-prefixes
  "Return Java package paths that have class file conflicts.
   e.g. `com/google/gson/Gson.class` → `com/google/gson`"
  [conflicts]
  (into #{}
        (keep (fn [{:keys [path]}]
                (let [last-slash (.lastIndexOf ^String path "/")]
                  (when (pos? last-slash)
                    (subs path 0 last-slash)))))
        conflicts))

;; Known conflicting packages. The test asserts on *package prefix* (stable) rather than
;; *lib* (order-dependent — the conflict handler only sees the second writer).
;; As we fix these, remove entries — the goal is to shrink this to #{}.
(def ^:private known-conflicting-prefixes
  '#{"jakarta/servlet"              ;; jetty-servlet vs jakarta.servlet-api — same API version
     "javax/annotation"             ;; jsr250-api vs jsr305 — annotation-only JARs
     "net/jcip/annotations"         ;; jcip-annotations vs stephenc jcip-annotations — same lib, two Maven coords
     "io/netty/buffer"              ;; databricks-jdbc-thin bundles custom Arrow netty buffers
     "org/apache/calcite/avatica"   ;; avatica vs avatica-core — Hive transitive dep
     ;; org/slf4j — handled by slf4j-conflict-handler (prefers org.slf4j/slf4j-api)
     "org/apache/hadoop"            ;; hadoop-common single-class overlap
     "org/apache/hive"})            ;; hive-common single-class overlap

(defn- prefix-matches?
  "True if `prefix` equals or is under any of the known prefixes."
  [prefix]
  (some (fn [known]
          (or (= prefix known)
              (.startsWith ^String prefix (str known "/"))))
        known-conflicting-prefixes))

(deftest class-file-conflicts-test
  (testing "No unexpected class file conflicts in the EE uberjar"
    ;; Builds an uberjar without AOT or resources, which takes a few seconds
    (let [conflicts    (uberjar/detect-class-conflicts @basis)
          prefixes     (conflicting-prefixes conflicts)
          unexpected   (sort (remove prefix-matches? prefixes))]
      (is (empty? unexpected)
          (str "Unexpected class file conflicts in packages:\n"
               (pr-str unexpected)
               "\nIf benign, add to known-conflicting-prefixes with a comment. "
               "If dangerous, add a conflict handler in build.uberjar.")))))

(deftest excluded-dependencies-absent-test
  (testing "Trimmed dependencies are absent from the EE uberjar basis"
    (let [libs (set (keys (:libs @basis)))]
      (is (not (contains? libs 'org.apache.poi/poi-ooxml-full)))
      (is (not (contains? libs 'io.grpc/grpc-xds)))
      (is (not (contains? libs 'io.grpc/grpc-googleapis))))))

(deftest ^:parallel dependency-ignore-patterns-test
  (let [patterns (map re-pattern @#'uberjar/dependency-ignore-patterns)
        ignored? (fn [path] (boolean (#'uber/exclude-from-uber? patterns path)))]
    (testing "keeps native binaries for supported 64-bit Linux, macOS, and Windows targets and GraalPy manifests"
      (doseq [path ["org/sqlite/native/Linux/x86_64/libsqlitejdbc.so"
                    "org/sqlite/native/Linux/aarch64/libsqlitejdbc.so"
                    "org/sqlite/native/Linux-Musl/x86_64/libsqlitejdbc.so"
                    "org/sqlite/native/Linux-Musl/aarch64/libsqlitejdbc.so"
                    "org/sqlite/native/Mac/x86_64/libsqlitejdbc.dylib"
                    "org/sqlite/native/Mac/aarch64/libsqlitejdbc.dylib"
                    "org/sqlite/native/Windows/x86_64/sqlitejdbc.dll"
                    "org/sqlite/native/Windows/aarch64/sqlitejdbc.dll"
                    "linux/amd64/libzstd-jni-1.6.0-3.so"
                    "linux/aarch64/libzstd-jni-1.6.0-3.so"
                    "darwin/x86_64/libzstd-jni-1.6.0-3.dylib"
                    "darwin/aarch64/libzstd-jni-1.6.0-3.dylib"
                    "win/amd64/libzstd-jni-1.6.0-3.dll"
                    "win/aarch64/libzstd-jni-1.6.0-3.dll"
                    "minicore/libsf_mini_core_linux_x86_64_glibc.so"
                    "minicore/libsf_mini_core_linux_aarch64_musl.so"
                    "minicore/libsf_mini_core_macos_aarch64.dylib"
                    "minicore/libsf_mini_core_windows_x86_64.dll"
                    "com/sun/jna/linux-x86-64/libjnidispatch.so"
                    "com/sun/jna/linux-aarch64/libjnidispatch.so"
                    "com/sun/jna/darwin-aarch64/libjnidispatch.jnilib"
                    "com/sun/jna/win32-x86-64/jnidispatch.dll"
                    "com/sun/jna/win32-aarch64/jnidispatch.dll"
                    "net/jpountz/util/linux/amd64/liblz4-java.so"
                    "net/jpountz/util/linux/aarch64/liblz4-java.so"
                    "net/jpountz/util/darwin/aarch64/liblz4-java.dylib"
                    "net/jpountz/util/windows/amd64/liblz4-java.dll"
                    "xerial/larray/native/Linux/amd64/liblarray.so"
                    "xerial/larray/native/Mac/x86_64/liblarray.jnilib"
                    "xerial/larray/native/Windows/amd64/larray.dll"
                    "META-INF/resources/libpython/ensurepip/_bundled/pip-24.3.1-py3-none-any.whl"
                    "META-INF/resources/linux/amd64/lib/graalpy25.0/modules/_sqlite3.graalpy250-312-native-x86_64-linux.so"
                    "META-INF/resources/linux/amd64/lib/graalpy25.0/modules/_testcapi.graalpy250-312-native-x86_64-linux.so"]]
        (is (not (ignored? path)) (str "Must keep supported entry: " path))))
    (testing "excludes unsupported OS/arch native binaries"
      (doseq [path ["org/sqlite/native/FreeBSD/x86_64/libsqlitejdbc.so"
                    "org/sqlite/native/Linux/ppc64/libsqlitejdbc.so"
                    "org/sqlite/native/Linux/armv7/libsqlitejdbc.so"
                    "org/sqlite/native/Linux-Musl/x86/libsqlitejdbc.so"
                    "org/sqlite/native/Windows/x86/sqlitejdbc.dll"
                    "aix/ppc64/libzstd-jni-1.6.0-3.so"
                    "freebsd/amd64/libzstd-jni-1.6.0-3.so"
                    "linux/s390x/libzstd-jni-1.6.0-3.so"
                    "win/x86/libzstd-jni-1.6.0-3.dll"
                    "minicore/libsf_mini_core_aix_ppc64.so"
                    "com/sun/jna/sunos-sparcv9/libjnidispatch.so"
                    "com/sun/jna/freebsd-x86-64/libjnidispatch.so"
                    "com/sun/jna/linux-riscv64/libjnidispatch.so"
                    "com/sun/jna/win32-x86/jnidispatch.dll"
                    "net/jpountz/util/linux/s390x/liblz4-java.so"
                    "xerial/larray/native/Linux/arm/liblarray.so"
                    "xerial/larray/native/Windows/x86/larray.dll"]]
        (is (ignored? path) (str "Must exclude unsupported entry: " path))))))
