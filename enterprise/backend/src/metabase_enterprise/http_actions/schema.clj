(ns metabase-enterprise.http-actions.schema
  "The schemas of the definitions of HTTP actions, which [[metabase-enterprise.http-actions.resolve/validate!]] checks
  every write against, and of a test run of one."
  (:require
   [malli.core :as mc]
   [malli.util :as mut]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase.actions.schema :as actions.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::http-action.identifier
  "The name of an HTTP action or of one of its parameters, which the SDK's TypeScript types use as a key."
  ::http-request.schema/name)

(def parameter-types
  "What each type of typed parameter is: `:mb`, its Metabase parameter type, `:value`, the schema of its values and
  default, and `:limits`, the schema of each limit it takes, of which `:required` are not optional."
  {"string"   {:mb :string/=    :value :string  :limits {:max_length pos-int?}}
   "integer"  {:mb :number/=    :value :int     :limits {:min :int :max :int}}
   "number"   {:mb :number/=    :value number?  :limits {:min number? :max number?}}
   "boolean"  {:mb :boolean/=   :value :boolean}
   "date"     {:mb :date/single :value :string}
   "datetime" {:mb :date/single :value :string}
   "enum"     {:mb :string/=    :value :string  :limits {:values [:sequential {:min 1} :string]} :required #{:values}}})

(defn- limit-entries
  "The map entries of the limits of `type`, a row of [[parameter-types]]: the required ones, or the others."
  [{:keys [limits required]} required?]
  (for [[k schema] limits
        :when      (= required? (contains? required k))]
    (if required? [k schema] [k {:optional true} schema])))

(defn- http-action-parameter
  "The schema of a typed parameter of an HTTP action of `type-name`, with the `entries` that type adds."
  [type-name & entries]
  (into [:map {:closed true}
         [:slug        ::http-action.identifier]
         [:type        [:= type-name]]
         [:name        {:optional true} :string]
         [:description {:optional true} [:maybe :string]]
         [:required    {:optional true} :boolean]
         [:hidden      {:optional true} :boolean]]
        entries))

(mr/def ::http-action.list-items
  "What each item of a list parameter is: a `type` and that type's limits, which `items` takes in place of the
  parameter's own. There are no lists of lists, and no booleans."
  (let [item-types (dissoc parameter-types "boolean")]
    (into [:multi {:dispatch (fn [items] (some-> (when (map? items) (:type items)) u/qualified-name))}]
          (concat
           (for [[type-name row] item-types]
             [type-name (into [:map {:closed true} [:type [:= type-name]]]
                              (concat (limit-entries row true) (limit-entries row false)))])
           [[::mc/default [:map [:type (into [:enum] (keys item-types))]]]]))))

(mr/def ::http-action.list-default
  "The default of a list parameter. Its items' type is a sibling's, `items.type`, which the schema can't read, so the
  value check types the items; every item type is a string or a number in JSON."
  [:sequential [:any {:json-schema {:anyOf [{:type "string"} {:type "number"}]}}]])

(def ^:private item-count [:int {:min 0 :max 1000}])

(mr/def ::http-action.parameter
  "A typed parameter of an HTTP action, which the server checks a value against before the call. `hidden` with a
  `default` makes a fixed value the caller can't set."
  (into [:multi {:dispatch (fn [parameter] (some-> (when (map? parameter) (:type parameter)) u/qualified-name))}]
        (concat
         (for [[type-name {:keys [value] :as row}] parameter-types]
           [type-name (apply http-action-parameter type-name
                             (concat (limit-entries row true) [[:default {:optional true} value]] (limit-entries row false)))])
         [["list" (http-action-parameter "list"
                                         [:items [:ref ::http-action.list-items]]
                                         [:min_items {:optional true} item-count]
                                         [:max_items {:optional true} item-count]
                                         [:default {:optional true} [:ref ::http-action.list-default]])]
          [::mc/default [:map [:type (into [:enum] (concat (keys parameter-types) ["list"]))]]]])))

(mr/def ::http-action.path
  "The part of an action's URL after its service's: empty, or a `/` and more but not `//`, with no query or fragment,
  so that it can't move the request to another host."
  [:re {:error/message "must be empty or start with a single /, and hold no ? or #"} #"^(?:/(?!/)[^?#]*)?(?![\s\S])"])

(mr/def ::http-action.request
  "The part of the request an HTTP action adds to its service's: its method, the path after the service's URL, its
  headers, query and body, and its timeout, which overrides the service's. Whether the user's identity is sent is the
  service's alone."
  (mut/merge (-> ::http-request.schema/request-template (mut/dissoc :url) (mut/dissoc :sign_identity))
             [:map [:path {:optional true} ::http-action.path]]))

(mr/def ::http-action.response
  "How an HTTP action reads the response: each key replaces its service's, but `cache`, which only narrows the
  service's: `false` keeps no result, and a TTL lowers the service's."
  (mut/merge ::http-request.schema/response
             [:map [:cache {:optional true} [:or [:= false] ::http-request.schema/cache]]]))

(mr/def ::http-action
  "The definition of an action of type `http_action`: the entity id of the service it calls, its typed parameters, its
  part of the request and how it reads the response."
  [:map {:closed true}
   [:service    ms/NanoIdString]
   [:parameters {:optional true} [:sequential ::http-action.parameter]]
   [:request    ::http-action.request]
   [:response   {:optional true} ::http-action.response]])

(mr/def ::effective-definition
  "What an HTTP action runs: its definition merged with its service's, with the whole request and the names of the
  secrets and env values the request uses."
  [:map {:closed true}
   [:service    ms/NanoIdString]
   [:parameters {:optional true} [:sequential ::http-action.parameter]]
   [:secrets    [:sequential ::http-request.schema/name]]
   [:env        [:sequential ::http-request.schema/name]]
   [:request    ::http-request.schema/request-template]
   [:response   {:optional true} ::http-request.schema/response]])

(mr/def ::http-action.definition
  "An HTTP action as a data app's `metabase.http-actions.ts` defines it: the keys of its YAML file but its collection,
  templates as written. Checked once the request has kept it as it arrived, so that a key it doesn't declare is refused
  rather than dropped; its type and entity id are checked on their own, and the rest as an import of its file checks
  it."
  [:map {:closed true}
   [:entity_id   {:optional true} [:maybe :string]]
   [:name        :string]
   [:description {:optional true} [:maybe :string]]
   [:type        :string]
   [:http_action ::lib.schema.common/open-json.object]])

(mr/def ::http-action.draft
  "An HTTP action that isn't saved, as a test of it sends it: its type and its definition."
  [:map {:closed true}
   [:type        ::actions.schema/type]
   [:http_action {:optional true} [:maybe ::lib.schema.common/open-json.object]]])

(mr/def ::http-action.test-run
  "What a test run of an HTTP action shows: the request as sent and, when one arrived, the raw response, and either the
  `result` fields or, when the request failed once rendered, the `error`, which names the `failure_when` condition
  that made a success status fail by its index and path. A `body` is a JSON value when its `content_type` is
  `application/json`, and its text, or nil for none, otherwise."
  [:map {:closed true}
   [:request  [:map {:closed true}
               [:method       :string]
               [:url          :string]
               [:headers      [:map-of :string :string]]
               [:body         :any]
               [:content_type [:maybe :string]]]]
   [:response {:optional true} [:map {:closed true}
                                [:status       :int]
                                [:headers      [:map-of :string :any]]
                                [:body         :any]
                                [:content_type [:maybe :string]]
                                [:truncated    :boolean]]]
   [:result   {:optional true} [:map-of :keyword :any]]
   [:error    {:optional true} [:map {:closed true}
                                [:message           :string]
                                [:error-code        :string]
                                [:failure-condition {:optional true} [:map {:closed true}
                                                                      [:index :int]
                                                                      [:path  :string]]]]]])
