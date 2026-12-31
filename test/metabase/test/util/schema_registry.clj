(ns metabase.test.util.schema-registry
  "Makes test runs fail when a schema is redefined. Whatever compiled the earlier definition keeps it, so in production
  a redefinition after startup could leave the old definition in use."
  (:require
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(defn- refusing-redefinition
  "Wrap `register!`, [[mr/register!]], to throw if a schema already has another definition."
  [register!]
  (fn [schema definition]
    (let [previous (mr/registered-schema schema)]
      (when-not (or (nil? previous) (= previous definition))
        (throw (ex-info (str schema " is already registered with another definition")
                        {:schema schema, :previous previous, :definition definition}))))
    (register! schema definition)))

(defn refuse-redefining!
  "Make [[mr/register!]] and [[mr/def]] throw from now on if a schema already has another definition. Don't call this in
  a process that evaluates a namespace again, such as a REPL, since that redefines schemas."
  []
  (alter-var-root #'mr/register! refusing-redefinition))
