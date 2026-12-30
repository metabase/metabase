(ns metabase.util.devtools
  "Preload magic to load cljs-devtools. Only imported by dev.ts in dev mode; no-op in production."
  ;; This special context is defined only for dev-mode CLJS builds; see shadow-cljs.edn.
  ;; In release builds, and JVM Clojure, this file is an empty namespace.
  #?(:cljs-dev (:require
                [devtools.core :as devtools])))

#?(:cljs-dev
   (do
     ;; The advanced mode check assumes bundled output is Closure advanced mode.
     ;; The reader conditionals empty this file in release builds, plus it is only required
     ;; from frontend/src/metabase/dev.ts, which is replaced with dev-noop.ts in release mode.
     (devtools/set-pref! :disable-advanced-mode-check true)
     (devtools/install!)
     (js/console.log "CLJS Devtools loaded")))
