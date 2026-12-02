(ns metabase.shadow.hooks
  "shadow-cljs build hooks for the CLJS build."
  (:require
   [shadow.build.closure :as closure])
  (:import
   (com.google.javascript.jscomp AbstractCompiler CompilerOptions CompilerPass CustomPassExecutionTime)
   (com.google.javascript.rhino Node)))

;;; With the `:shadow-keywords` compiler option, shadow-cljs emits keyword constants as
;;; `shadow$keyword_fqn("ns", "name")` instead of `new cljs.core.Keyword("ns", "name", "ns/name", 123456)`, dropping
;;; the duplicated full name and the precomputed hash. But it only adds the definitions of `shadow$keyword` and
;;; `shadow$keyword_fqn` to the Closure inputs for targets like `:browser`, never for `:npm-module`, so there the
;;; output fails at load time. This hook adds those same definitions (`shadow.build.closure/constants-inject`) to the
;;; end of `goog/base.js`, which loads before any CLJS code. Closure sees them, so it also shortens the helper names.

(defn- add-define-shadow-keyword-helpers-pass [^AbstractCompiler compiler ^CompilerOptions closure-opts _state]
  (.addCustomPass
   closure-opts CustomPassExecutionTime/BEFORE_CHECKS
   (reify CompilerPass
     (process [_ _externs root]
       (let [^Node base (or (some (fn [^Node script]
                                    (when (= "goog/base.js" (.getSourceFileName script)) script))
                                  (.children root))
                            (throw (ex-info "goog/base.js not found" {})))
             ^Node defs (.parseSyntheticCode compiler "shadow-keyword-helpers.js" closure/constants-inject)]
         (doseq [^Node child (vec (.children defs))]
           (.addChildToBack base (.srcrefTree (.detach child) base)))
         (.reportChangeToEnclosingScope compiler (.getLastChild base)))))))

(defn define-shadow-keyword-helpers
  "Build hook that makes the `:shadow-keywords` compiler option work for `:npm-module` release builds, by defining the
  helper functions shadow-cljs leaves out for that target."
  {:shadow.build/stage :configure}
  [build-state]
  (cond-> build-state
    (and (= :release (:shadow.build/mode build-state))
         (= :npm-module (get-in build-state [:shadow.build/config :target]))
         (get-in build-state [:compiler-options :shadow-keywords]))
    (update-in [:compiler-options :closure-configurators] (fnil conj []) add-define-shadow-keyword-helpers-pass)))
