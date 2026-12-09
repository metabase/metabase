(ns metabase.actions.http-action
  "Actions that send an HTTP request, of type `http_action`, as the rest of the actions module
  sees them: their types, the feature they need, and the hooks into their checks, parameters and runs, which the data
  apps feature implements."
  (:require
   [clojure.string :as str]
   [metabase.actions.schema :as actions.schema]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]))

(set! *warn-on-reflection* true)

(defn http-type?
  "Whether `action-or-type`, an Action or the type of one, is an HTTP action."
  [action-or-type]
  (contains? actions.schema/http-types
             (some-> (if (map? action-or-type) (:type action-or-type) action-or-type) keyword)))

(defn check-enabled
  "Throws a 402 unless the instance has the data apps feature, which HTTP actions need: data apps and the admin test are
  their only callers. Given `action-or-type`, only when it is an HTTP action."
  ([]
   (premium-features/assert-has-feature :data-apps (tru "HTTP actions")))
  ([action-or-type]
   (when (http-type? action-or-type)
     (check-enabled))))

(def checked-columns
  "The columns of an Action that [[validate!]] reads."
  #{:name :type :http_action
    :model_id :public_uuid :parameters :parameter_mappings :visualization_settings})

(defn errors-summary
  "`errors`, messages by key, as one line."
  [errors]
  (str/join "; " (for [[k message] (sort-by key errors)] (str (u/qualified-name k) ": " message))))

(defn- feature-error []
  (premium-features/ee-feature-error (tru "HTTP actions")))

(defenterprise validate!
  "Throws a 400 whose `:errors` map the path of each wrong part of the first of the HTTP `actions`, about to be written,
  that is wrong, unless their names and definitions are valid. `import?` is true when an import writes them. Without
  the data apps feature they are stored unchecked: only an import writes them."
  metabase-enterprise.http-actions.resolve
  [_actions _import?]
  nil)

(defenterprise without-unknown-keys
  "`definition`, the `http_action` of an HTTP action, without the keys its schema doesn't declare, which an import
  drops as it drops the keys any entity's spec doesn't read. Kept whole without the enterprise code, which holds the
  schemas."
  metabase-enterprise.http-actions.resolve
  [definition]
  definition)

(defenterprise export-dependencies
  "The `[model id]` of the service each of the Actions `actions` names, a set for each: none without enterprise code,
  which holds services."
  metabase-enterprise.http-actions.resolve
  [actions]
  (mapv (constantly #{}) actions))

(defenterprise import-dependencies
  "The `[model ref]` of the service each of the Action `entities` names, a set for each: none without enterprise code,
  which holds services."
  metabase-enterprise.http-actions.resolve
  [entities]
  (mapv (constantly #{}) entities))

(defenterprise computed-parameters
  "The parameters of an Action with the `http_action` definition `http-action-map`, in the shape of the `:parameters` of
  every Action. None without the data apps feature."
  metabase-enterprise.http-actions.parameter
  [_http-action-map]
  [])

(defenterprise with-statuses
  "`actions` with the status of each HTTP action among them as its `:status`: whether it can run on this instance, and
  why not. Unchanged without the data apps feature."
  metabase-enterprise.http-actions.resolve
  [actions]
  actions)

(defenterprise dependencies-by-id
  "The dependencies of each of the HTTP `actions`, by its id, as `{entity-type #{entity-id}}`: the service it names,
  read for all of them at once. None without the data apps feature."
  metabase-enterprise.http-actions.resolve
  [_actions]
  {})

(defenterprise execute!
  "Run the HTTP `action` with `request-parameters`, the caller's values by parameter slug, under the grant in `opts`,
  and return the `result` fields its response declares, by name. Throws a 402 without the data apps feature."
  metabase-enterprise.http-actions.execute
  [_action _request-parameters _opts]
  (throw (feature-error)))
