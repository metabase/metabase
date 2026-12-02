(ns metabase.shadow.hooks
  "shadow-cljs build hooks for the CLJS build."
  (:require
   [cljs.compiler :as comp]
   [cljs.env :as env]
   [shadow.build.closure :as closure]
   [shadow.build.compiler])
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

(defn- add-cache-affecting-option!
  "shadow-cljs reuses cached compiled output only when a fixed list of options is unchanged; add `option` to that list."
  [option]
  (alter-var-root #'shadow.build.compiler/cache-affecting-options
                  (fn [paths]
                    (let [path [:compiler-options option]]
                      (cond-> paths
                        (not (some #{path} paths)) (conj path))))))

;;; The compiler emits every vector literal with fewer than 32 items as
;;; `new cljs.core.PersistentVector(null, 3, 5, cljs.core.PersistentVector.EMPTY_NODE, [a, b, c], null)`, which is
;;; about 35 bytes around the items even after Closure renames everything. Longer vectors already use
;;; `cljs.core.PersistentVector.fromArray([...], true)`, which for fewer than 32 items builds exactly the same object
;;; (`true` means the fresh array is used as-is, without a copy). When the compiler option
;;; `:metabase/compact-vector-literals` is true, all non-empty vector literals, including quoted constants, use
;;; `fromArray`. The cost at runtime is one extra function call and length check per literal.

(defonce ^:private original-emit-vector comp/emit-vector)

(defn- compact-emit-vector [items comma-sep]
  (if (and (seq items)
           (some-> env/*compiler* deref (get-in [:options :metabase/compact-vector-literals])))
    (comp/emits "cljs.core.PersistentVector.fromArray([" (comma-sep items) "], true)")
    (original-emit-vector items comma-sep)))

(defn compact-vector-literals
  "Build hook that installs [[compact-emit-vector]]. It only has an effect in builds that set the
  `:metabase/compact-vector-literals` compiler option, and it makes that option invalidate the shadow-cljs cache."
  {:shadow.build/stage :configure}
  [build-state]
  (alter-var-root #'comp/emit-vector (constantly compact-emit-vector))
  (add-cache-affecting-option! :metabase/compact-vector-literals)
  build-state)
