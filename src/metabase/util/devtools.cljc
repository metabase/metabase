(ns metabase.util.devtools
  "Preload magic to load cljs-devtools. Imported by `frontend/src/metabase/dev.ts` in `:cljs-dev` builds; empty
  namespace in release and JVM Clojure builds."
  #?(:cljs-dev (:require
                [devtools.core :as devtools])))

#?(:cljs-dev
   (do
     ;; Disable the advanced-mode check, which assumes bundled output is Closure advanced mode.
     (devtools/set-pref! :disable-advanced-mode-check true)
     (devtools/install!)
     (js/console.log "CLJS Devtools loaded")))
