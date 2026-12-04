(ns metabase-enterprise.data-apps.generate.schema
  "The `src/metabase.schema.ts` file of a data app: the TypeScript module describing the Library's published tables,
  with their fields, segments and measures, and its metrics, for the `Lib.createTestQuery` DSL, whose entries'
  `/* metadata: {...} */` blocks carry context for humans and agents, and the HTTP actions the app may call, which type
  its `useAction` calls.

    (-> (fetch-items) create-schema render-typescript)

  [[fetch-items]] is the only impure stage, and reads through
  [[metabase-enterprise.data-apps.generate.schema.source/SchemaSource]]. Which keys render as runtime data vs metadata
  is policy in `metabase-enterprise.data-apps.generate.schema.render`; TypeScript syntax lives only in the
  `metabase-enterprise.data-apps.generate.schema.javascript` printer. The table and metric details lookups read-check
  the current user, so callers outside a request must bind a current-user context first."
  (:require
   [clojure.set :as set]
   [metabase-enterprise.data-apps.generate.schema.common :as schemas.common]
   [metabase-enterprise.data-apps.generate.schema.javascript :as schemas.javascript]
   [metabase-enterprise.data-apps.generate.schema.render :as schemas.render]
   [metabase-enterprise.data-apps.generate.schema.source :as schemas.source]
   [metabase.system.core :as system])
  (:import
   (java.time Instant)))

(set! *warn-on-reflection* true)

(def Items
  "Fetched schema entities, ready for pure assembly by [[create-schema]]."
  [:map {:closed true}
   [:tables       [:sequential :map]]
   [:metrics      [:sequential :map]]
   [:http-actions [:sequential :map]]])

(def Selection
  "The ids that narrow the Library's published tables and its metrics, a nil or empty set keeping them all, and the
  entity ids of the HTTP actions to type, a nil or empty set typing none."
  [:map {:closed true}
   [:table-ids  {:optional true} [:maybe [:set :int]]]
   [:metric-ids {:optional true} [:maybe [:set :int]]]
   [:action-ids {:optional true} [:maybe [:set :string]]]])

(defn fetch-items
  "Fetches the Library's metrics and published tables, narrowed by a [[Selection]], the tables the metrics are backed
  by, and the HTTP actions of the selection."
  ([selection]
   (fetch-items schemas.source/app-db-source selection))
  ([source {:keys [table-ids metric-ids action-ids]}]
   (let [{:keys [data-collection-ids metric-collection-ids]} (schemas.source/library-scope source)
         metrics   (schemas.source/metrics source metric-collection-ids metric-ids)
         table-ids (set/union (into #{} (map :id) (schemas.source/library-tables source data-collection-ids table-ids))
                              (into #{} (mapcat :mappedTableIds) metrics))]
     {:tables       (vec (schemas.source/tables source table-ids))
      :metrics      (vec metrics)
      :http-actions (if (seq action-ids)
                      (vec (schemas.source/http-actions source action-ids))
                      [])})))

(defn create-schema
  "Assembles fetched [[Items]] into the schema value; `info` optionally pins `:generated-at` and `:instance-url`,
  which default to the current time and the configured site URL."
  ([items]
   (create-schema items nil))
  ([{:keys [tables metrics http-actions]} {:keys [generated-at instance-url]}]
   (array-map
    :schemaVersion 4
    :generatedAt   (str (or generated-at (Instant/now)))
    :metabase      {:instanceUrl (or instance-url (system/site-url))}
    :tables        (schemas.common/keyed-map tables)
    :metrics       (schemas.common/keyed-map metrics)
    :httpActions   (schemas.common/keyed-map http-actions))))

(defn render-typescript
  "Renders a schema value as an ES module of `as const` TypeScript constants."
  [schema]
  (-> schema
      schemas.render/schema->ast
      schemas.javascript/render-js))

(defn generate
  "The `src/metabase.schema.ts` file of a data app, at its path in the app's directory, for a [[Selection]]."
  [selection]
  [{:path     "src/metabase.schema.ts"
    :contents (-> (fetch-items selection) create-schema render-typescript)}])
