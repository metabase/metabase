(ns metabase-enterprise.data-apps.generate
  "The TypeScript files of a data app, generated from the questions and implicit actions of its YAML files."
  (:require
   [clojure.string :as str]
   [metabase.actions.core :as actions]
   [metabase.lib-be.core :as lib-be]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.types.core]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

(comment metabase.types.core/keep-me)

(defn- column-js-type
  "The `jsType` of the result column `column`."
  [{:keys [base_type effective_type]}]
  (condp #(isa? %2 %1) (keyword (or effective_type base_type))
    :type/Boolean  "boolean"
    :type/Number   "number"
    :type/Temporal "Date"
    :type/Text     "string"
    :type/TextLike "string"
    "unknown"))

(def ^:private parameter-js-types
  "The `jsType` of the parameters of an implicit action, by their type."
  {:number "number", :date "Date", :boolean "boolean", :text "string"})

(defn- entry
  "The line of a TypeScript object literal that maps `k` to `properties`, a sequence of `[key value]`."
  [k properties]
  (format "    %s: { %s }," (json/encode k) (str/join ", " (for [[p v] properties] (str p ": " (json/encode v))))))

(defn- definition
  "The export named `export-name` of the `properties`, a sequence of `[key value]`, and of the `entries` under
  `entries-key`, passed to `define`."
  [define export-name properties entries-key entries]
  (str/join "\n" (concat [(format "export const %s = %s({" export-name define)]
                         (for [[p v] properties] (format "  %s: %s," p (json/encode v)))
                         [(format "  %s: {" entries-key)]
                         entries
                         ["  },"
                          "});"
                          ""])))

(defn- file
  "The generated file at `path` that imports `define` and has the `definitions`."
  [path define definitions]
  {:path     path
   :contents (str "// Generated from the app's YAML files. Do not edit: change those and generate this file again.\n"
                  (format "import { %s } from \"@metabase/embedding-sdk-react/data-app\";\n\n" define)
                  (str/join "\n" definitions))})

(defn queries
  "The `metabase.queries.ts` file with a `defineQuery` export for each of `questions`, with the columns its query
  returns."
  [questions]
  (lib-be/with-metadata-provider-cache
    (file "src/metabase.queries.ts"
          "defineQuery"
          (mapv (fn [{export-name :name, :keys [entity_id query]}]
                  (definition "defineQuery" export-name [["entityId" entity_id]] "columns"
                    (for [column (qp.preprocess/query->expected-cols query)]
                      (entry (:name column) [["type" "column"]
                                             ["name" (:name column)]
                                             ["displayName" (:display_name column)]
                                             ["jsType" (column-js-type column)]]))))
                questions))))

(defn actions
  "The `metabase.actions.ts` file with a `defineAction` export for each of `implicit-actions`, with its parameters. An
  action that updates a row requires only its row key, since it leaves alone the columns it is not given."
  [implicit-actions]
  (let [adhoc (for [{:keys [name kind table_id]} implicit-actions]
                {:name name, :type :implicit, :kind kind, :table_id table_id})]
    (actions/check-implicit-actions-table-pk adhoc)
    (file "src/metabase.actions.ts"
          "defineAction"
          (mapv (fn [{export-name :name, :keys [entity_id kind]} {:keys [parameters]}]
                  (when (empty? parameters)
                    (throw (ex-info (tru (str "The action {0} has no parameters: its table has no column it can write, or "
                                              "two columns whose names differ only in case or punctuation.")
                                         export-name)
                                    {:status-code 400})))
                  (definition "defineAction" export-name
                    [["entityId" entity_id] ["kind" (u/qualified-name kind)]]
                    "parameters"
                    (for [{:keys [id required], param-type :type, :as parameter} parameters]
                      (entry id [["jsType" (parameter-js-types param-type "unknown")]
                                 ["required" (if (= :row/update kind)
                                               (actions/row-key-parameter? parameter)
                                               (boolean required))]]))))
                implicit-actions
                (actions/adhoc-actions adhoc)))))
