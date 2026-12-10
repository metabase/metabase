(ns mage.dev-instance.repository-test
  "Drives the `dev-instance` command with component files in a temporary repository component directory."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [mage.dev-instance.core :as dev-instance]))

(set! *warn-on-reflection* true)

(defn- mage!
  "Runs the command with `args` and the repository component directory `repository-dir`. Returns what it
  printed."
  [root repository-dir components & args]
  (with-out-str
    (dev-instance/dev-instance! {:args           (vec args)
                                 :root           (str root)
                                 :repository-dir (some-> repository-dir str)
                                 :components     components
                                 :env            {}
                                 :poll-ms        1})))

(defn- error-message!
  "The message of the error that the command stops with, or nil when it does not fail."
  [root repository-dir components & args]
  (try
    (apply mage! root repository-dir components args)
    nil
    (catch clojure.lang.ExceptionInfo e
      (ex-message e))))

(defn- write-marker-file!
  "Writes, in `repository-dir`, the component file of a component named `component-name`. The component counts
  as running while its marker file exists in the worktree."
  [repository-dir component-name]
  (spit (str (fs/path repository-dir (str component-name ".clj")))
        (str/join "\n"
                  (map pr-str
                       [(list 'ns (symbol (str "repository-test." component-name)) '(:require [babashka.fs :as fs]))
                        (list 'defn 'marker '[settings]
                              (list 'fs/path '(:root settings) (str component-name ".running")))
                        {:name   component-name
                         :start  '(fn [{:keys [settings]}] (spit (str (marker settings)) "") nil)
                         :stop   '(fn [{:keys [settings]}] (fs/delete-if-exists (marker settings)))
                         :status '(fn [{:keys [settings]}]
                                    {:state (if (fs/exists? (marker settings)) :running :stopped)})}]))))

(defn- built-in
  "A component that starts nothing."
  [component-name]
  {:name   component-name
   :start  (constantly nil)
   :stop   (constantly nil)
   :status (constantly {:state :stopped})})

(deftest a-repository-component-is-turned-on-by-name-test
  (fs/with-temp-dir [root {}]
    (fs/with-temp-dir [repository-dir {}]
      (write-marker-file! repository-dir "extras")
      (testing "it is off unless --with names it"
        (is (not (str/includes? (mage! root repository-dir [] "up") "extras")))
        (is (re-find #"extras\s+stopped" (mage! root repository-dir [] "status"))))
      (testing "--with NAME turns it on, and the choice is saved"
        (is (str/includes? (mage! root repository-dir [] "up" "--with" "extras") "extras: started"))
        (is (re-find #"extras\s+running" (mage! root repository-dir [] "status")))
        (is (str/includes? (mage! root repository-dir [] "up") "extras: unchanged")))
      (testing "stop stops it"
        (mage! root repository-dir [] "stop")
        (is (not (fs/exists? (fs/path root "extras.running")))))
      (testing "--help lists it"
        (is (re-find #"Components:\s+extras" (mage! root repository-dir [] "--help")))))))

(deftest no-repository-directory-test
  (fs/with-temp-dir [root {}]
    (testing "nothing is loaded without a repository component directory"
      (is (= "Unknown component \"extras\" in --with. The components are: built."
             (error-message! root nil [(built-in "built")] "up" "--with" "extras"))))
    (testing "a directory that does not exist yields no component"
      (is (str/includes? (mage! root (fs/path root "missing") [(built-in "built")] "up") "built: started")))))

(deftest bad-repository-files-test
  (fs/with-temp-dir [root {}]
    (testing "a file that fails to load is one error that names the file, for every subcommand"
      (fs/with-temp-dir [repository-dir {}]
        (let [file (str (fs/path repository-dir "broken.clj"))]
          (spit file "(no-such-function)")
          (doseq [subcommand ["up" "stop" "status"]]
            (is (str/starts-with? (error-message! root repository-dir [] subcommand)
                                  (str "Could not load the component file " file ": ")))))))
    (testing "a file whose component has the name of another component is an error that names the file"
      (fs/with-temp-dir [repository-dir {}]
        (write-marker-file! repository-dir "built")
        (is (= (str "The component file " (fs/path repository-dir "built.clj") " yields a component named"
                    " \"built\", and another component has that name.")
               (error-message! root repository-dir [(built-in "built")] "status")))))))
