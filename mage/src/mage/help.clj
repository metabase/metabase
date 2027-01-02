(ns mage.help
  "What `./bin/mage` prints with no arguments."
  (:require
   [bling.banner :refer [banner]]
   [bling.fonts.ansi-shadow :as ansi-shadow]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [mage.color :as c]
   [mage.util :as u]))

(set! *warn-on-reflection* true)

(defn- zen []
  (mapv (comp #(str (c/bold "Zen") " of Metabase: " %) #(apply str %) #(drop 2 %))
        (filter (fn [x] (str/starts-with? x "-"))
                (str/split-lines (slurp "zen.md")))))

(defn- tip-o-day []
  (rand-nth
   (concat ["You can use `./bin/mage <task> --help` to get more information? It works with every task."
            "Remember: You can check private tasks with `./bin/mage ls`"
            "Fun fact: The word 'mage' comes from the Latin 'magus', meaning 'wise'"
            (str "Pro tip: You can setup autocomplete for mage to speed up your workflow with " (c/cyan  "./bin/mage alias."))]
           (zen))))

(defn print-help
  "Print the banner, the public tasks and a tip."
  []
  (println
   (banner {:font ansi-shadow/ansi-shadow
            :text (str (when (> (rand-int 100) 98) (str (u/sh "whoami") "'s ")) "Mage")
            :gradient-direction (rand-nth [:to-top :to-bottom :to-right :to-left])
            :margin-left 3
            :margin-top 1
            :gradient-colors (rand-nth [[:green :blue] [:red :magenta] [:orange :purple] [:cool :warm]])}))
  (flush)
  (println (c/bold " ✨ Metabase Automation Genius Engine ✨"))
  (println "")
  (println "The following tasks are available:\n")
  (println (u/grouped-tasks-help (:tasks (edn/read-string (slurp (str u/project-root-directory "/bb.edn"))))
                                 (u/terminal-width)))
  (println "")
  (println (tip-o-day)))
