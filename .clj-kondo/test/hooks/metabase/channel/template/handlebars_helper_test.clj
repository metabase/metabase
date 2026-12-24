(ns hooks.metabase.channel.template.handlebars-helper-test
  (:require
   [clj-kondo.hooks-api :as hooks]
   [clojure.test :refer :all]
   [hooks.metabase.channel.template.handlebars-helper :as handlebars-helper]))

(deftest ^:parallel defhelper-test
  (is (= '(do
            (defn format-name*
              "Format a name with title and uppercase options."
              [name]
              ;; TODO ((Cam 2026-12-11) this doesn't look right
              ((upper-case name)))
            (defn format-name
              "Format a name with title and uppercase options."
              [name]
              ((upper-case name))))
         (-> '(defhelper
                format-name
                "Format a name with title and uppercase options."
                [name]
                (upper-case name))
             pr-str
             hooks/parse-string
             (as-> $node {:node $node})
             handlebars-helper/defhelper
             :node
             hooks/sexpr))))
