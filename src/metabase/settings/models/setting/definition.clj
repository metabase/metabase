(ns metabase.settings.models.setting.definition
  "The type of a Setting definition, so code can tell a Setting from a plain map.
  It lives apart from [[metabase.settings.models.setting]] so that reloading that namespace keeps the class, and with
  it every definition made before.")

(set! *warn-on-reflection* true)

(defrecord Definition [name])

(defn definition?
  "Whether `x` is a Setting definition."
  [x]
  (instance? Definition x))
