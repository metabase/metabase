(ns metabase.settings.definitions
  "Reads and writes of Settings through their definitions, the values that [[metabase.settings.core/defsetting]] puts in
  `<name>-setting` vars:

    (setting-def/get channel.settings/email-from-name-setting)
    (setting-def/set! channel.settings/email-from-name-setting \"Metabase\")
    (setting-def/clear! channel.settings/email-from-name-setting)

  Each function throws for anything but a definition, so a keyword or string never stands in for a Setting here.
  The generated getter and setter, and [[metabase.settings.core/get]], see the same values.
  Code that has only a name, such as the settings API, calls [[metabase.settings.core/resolve-setting]] first."
  (:refer-clojure :exclude [get])
  (:require
   [metabase.settings.models.setting :as setting]
   [metabase.settings.models.setting.definition :as setting.definition]))

(set! *warn-on-reflection* true)

(defn- check-definition [x]
  (when-not (setting.definition/definition? x)
    ;; a value passed by mistake could be a secret, so name only its type
    (throw (ex-info (format "Expected a Setting definition, got %s" (some-> x class .getName))
                    {:type (class x)})))
  x)

(defn get
  "The value of the Setting `definition`, as its getter returns it."
  [definition]
  (setting/get (check-definition definition)))

(defn get-all
  "The values of several Settings, all read at one moment. `definitions` is a map of any keys to definitions, and the
  result has the same keys. See [[metabase.settings.core/with-grouped-read]]."
  [definitions]
  (run! check-definition (vals definitions))
  (setting/do-with-grouped-read #(update-vals definitions setting/get)))

(defn set!
  "Set the Setting `definition` to `value`, through its setter. `value` can't be nil: use [[clear!]] to remove a value."
  [definition value]
  (check-definition definition)
  (when (nil? value)
    (throw (ex-info (format "Use clear! to remove the value of Setting %s" (name (:name definition)))
                    {:setting (:name definition)})))
  (setting/set! definition value))

(defn clear!
  "Pass nil to the setter of the Setting `definition`. The default setter then removes the stored value."
  [definition]
  (setting/set! (check-definition definition) nil))
