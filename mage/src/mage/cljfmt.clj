(ns mage.cljfmt
  (:require
   [babashka.process :as process]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [mage.util :as u]))

(set! *warn-on-reflection* true)

(defn classpath
  "Resolve the JVM formatter classpath using the same pin as Babashka."
  []
  (let [root u/project-root-directory
        pin  (get-in (edn/read-string (slurp (io/file root "bb.edn"))) [:deps 'dev.weavejester/cljfmt])
        deps {:paths [(str (io/file root "mage" "src"))]
              :deps  {'dev.weavejester/cljfmt pin}}]
    ;; Resolve outside the application deps.edn to keep its dependencies off the classpath.
    (-> (process/shell {:dir (io/file root "mage") :out :string}
                       "clojure" "-Srepro" "-Sdeps" (pr-str deps) "-Spath")
        :out
        str/trim-newline)))

(defn check-command
  "Return the JVM command to check formatting from the working tree."
  [classpath {:keys [pr diff-base]}]
  (cond-> ["java" "-Xmx4g" "-cp" classpath "clojure.main" "-m" "mage.cljfmt-check"]
    pr (conj "--pr" (or diff-base ""))))

(defn run-all!
  "Format every file, or only check them when `force-check?` is true, on the JVM.
  Preserves the JVM formatter's exit code."
  [force-check?]
  (let [{:keys [exit]} (process/shell {:dir u/project-root-directory :continue true}
                                      "java" "-Xmx4g" "-cp" (classpath) "clojure.main" "-m" "mage.cljfmt-check"
                                      (if force-check? "--check-all" "--fix-all"))]
    (when-not (zero? exit)
      (u/exit exit))))

(defn check!
  "Check formatting, preserving the JVM formatter's exit code."
  [{:keys [options]}]
  (let [{:keys [exit]} (apply process/shell {:dir u/project-root-directory :continue true}
                              (check-command (classpath) options))]
    (when-not (zero? exit)
      (u/exit exit))))
