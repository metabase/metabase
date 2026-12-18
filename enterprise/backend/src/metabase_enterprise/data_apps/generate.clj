(ns metabase-enterprise.data-apps.generate
  "The TypeScript files of a data app, generated from the questions and actions of its YAML files."
  (:require
   [clojure.string :as str]
   [flatland.ordered.map :as ordered-map]
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.actions.core :as actions]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.schema.temporal-bucketing :as lib.schema.temporal-bucketing]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.types.core]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

(comment metabase.types.core/keep-me)

(defn- column-js-type
  "The `jsType` of the result column `column`."
  [{:keys [base_type effective_type unit]}]
  ;; A part of a date, like the day of the week, is an integer, though the column keeps its date type when the query
  ;; comes from a file, whose reference names no type.
  (if (contains? lib.schema.temporal-bucketing/datetime-integer-extraction-units (keyword unit))
    "number"
    (condp #(isa? %2 %1) (keyword (or effective_type base_type))
      :type/Boolean  "boolean"
      :type/Number   "number"
      :type/Temporal "Date"
      :type/Text     "string"
      :type/TextLike "string"
      "unknown")))

(def ^:private parameter-js-types
  "The `jsType` of the parameters of an implicit action, by their type."
  {:number "number", :date "Date", :boolean "boolean", :text "string"})

(defn- literal
  "`value` as TypeScript, a map as an object literal with its keyword keys bare and its string keys quoted. A map that
  holds another map takes one line per entry, indented under `indent`; any other map takes one line."
  [indent value]
  (if-not (map? value)
    (json/encode value)
    (let [entries (for [[k v] value]
                    (str (if (keyword? k) (name k) (json/encode k)) ": " (literal (str indent "  ") v)))]
      (cond
        (empty? value)           "{}"
        (some map? (vals value)) (str "{\n" (str/join (for [entry entries] (str indent "  " entry ",\n"))) indent "}")
        :else                    (str "{ " (str/join ", " entries) " }")))))

(defn- file
  "The text of a generated file, which `mb data-app <command>` writes from the app's `source` files, with an export for
  each of `definitions`, each `[export-name define definition]`: its name, the function that defines it, and the map
  that function takes."
  [command source definitions]
  (str "// Generated from the app's " source " files by `mb data-app " command " <slug>`. "
       "Do not edit: change those files and run the command again.\n"
       "import { " (str/join ", " (sort (distinct (map second definitions))))
       " } from \"@metabase/embedding-sdk-react/data-app\";\n"
       (str/join (for [[export-name define definition] definitions]
                   (str "\nexport const " export-name " = " define "(" (literal "" definition) ");\n")))))

(defn queries
  "The text of the `metabase.queries.ts` file with a `defineQuery` export for each of `questions`, with the columns
  its query returns."
  [questions]
  (lib-be/with-metadata-provider-cache
    (file "generate-queries"
          "question"
          (for [{export-name :name, :keys [entity_id query]} questions]
            [export-name
             "defineQuery"
             {:entityId entity_id
              :columns  (into (ordered-map/ordered-map)
                              (for [{column-name :name, :as column} (qp.preprocess/query->expected-cols query)]
                                [column-name {:type        "column"
                                              :name        column-name
                                              :displayName (:display_name column)
                                              :jsType      (column-js-type column)}]))}]))))

(defn- implicit-action-definitions
  "The `defineAction` definition of each of `implicit-actions`, with the parameters its runs take as its form settings
  leave them: none for a field they hide, and an optional one for a field they give a default. An action that updates
  a row requires only its row key, since it leaves alone the columns it is not given."
  [implicit-actions]
  (let [adhoc (for [{:keys [name kind table_id visualization_settings]} implicit-actions]
                (cond-> {:name name, :type :implicit, :kind kind, :table_id table_id}
                  visualization_settings (assoc :visualization_settings visualization_settings)))]
    (actions/check-implicit-actions-table-pk adhoc)
    (map (fn [{export-name :name, :keys [entity_id kind]} {:keys [parameters], :as action}]
           (when (empty? parameters)
             (throw (ex-info (tru (str "The action {0} has no parameters: its table has no column it can write, or "
                                       "two columns whose names differ only in case or punctuation.")
                                  export-name)
                             {:status-code 400})))
           (let [visible-ids (actions/visible-parameter-ids action)
                 defaults    (actions/parameter-defaults action)]
             {:entityId   entity_id
              :kind       (u/qualified-name kind)
              :parameters (into (ordered-map/ordered-map)
                                (for [{:keys [id required], param-type :type, :as parameter} parameters
                                      :when (contains? visible-ids id)]
                                  [id {:jsType   (parameter-js-types param-type "unknown")
                                       ;; A run that leaves out a field with a default writes the default, which on
                                       ;; an update replaces the column's value.
                                       :required (if (= :row/update kind)
                                                   (or (actions/row-key-parameter? parameter)
                                                       (contains? defaults id))
                                                   (and (boolean required) (not (contains? defaults id))))}]))}))
         implicit-actions
         (actions/adhoc-actions adhoc))))

(defn- check-http-action
  "Throws a 400 for the HTTP action `item` whose definition the schema of an HTTP action refuses, which a pull checks
  against its service too."
  [{export-name :name, :keys [http_action]}]
  (when-let [problems (seq (http-request/schema-problems ::http-actions.schema/http-action http_action []))]
    (throw (http-request/refusal (tru "The HTTP action {0} is invalid:" export-name)
                                 (http-request/problem-errors problems)))))

(defn- service-results
  "The `response.result` of each service that the HTTP action `items` name and the instance has, by entity ID."
  [items]
  (into {}
        (keep (fn [[entity-id service]] (some->> (get-in service [:response :result]) (vector entity-id))))
        (http-request/services-by-entity-id (into #{} (map #(get-in % [:http_action :service])) items))))

(defn- http-action-definition
  "The `defineHttpAction` definition of `http-action`: its entity ID, the type of each parameter a caller sets, required
  when a call needs it, with an enum's values and a list's items, and the type of each field of the result it returns,
  its own or else its service's from `service-results`, by name."
  [{:keys [entity_id http_action]} service-results]
  (let [{:keys [parameters response service]} http_action
        ;; as a run merges the action's response over its service's
        result (if (contains? response :result) (:result response) (get service-results service))]
    (cond-> {:entityId   entity_id
             :parameters (into (ordered-map/ordered-map)
                               (for [{:keys [slug hidden required default values items], param-type :type} parameters
                                     :when (not hidden)]
                                 [slug (cond-> {:type param-type}
                                         (and required (nil? default)) (assoc :required true)
                                         values                        (assoc :values values)
                                         items                         (assoc :items (select-keys items [:type :values])))]))}
      (seq result)
      (assoc :result (into (ordered-map/ordered-map)
                           (for [[field-name field] (sort-by (comp u/qualified-name key) result)]
                             [(u/qualified-name field-name)
                              (cond
                                (string? field) field
                                (:values field) {:type (:type field) :values (:values field)}
                                :else           (:type field))]))))))

(defn actions
  "The text of the `metabase.actions.ts` file with an export for each of `items`, in their order: a `defineAction` for
  an implicit action, and a `defineHttpAction` for an HTTP action, which declares the types of its parameters and result
  but nothing of its request."
  [items]
  (let [http?    #(= "http_action" (some-> (:type %) u/qualified-name))
        http     (filter http? items)
        _        (run! check-http-action http)
        results  (when (seq http) (service-results http))
        implicit (remove http? items)
        defined  (zipmap (map :name implicit) (when (seq implicit) (implicit-action-definitions implicit)))]
    (file "generate-actions"
          "action"
          (for [{export-name :name, :as item} items]
            (if (http? item)
              [export-name "defineHttpAction" (http-action-definition item results)]
              [export-name "defineAction" (defined export-name)])))))
