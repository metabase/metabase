(ns metabase-enterprise.http-actions.schema
  "The schemas of the definitions of HTTP actions, which [[metabase-enterprise.http-actions.resolve/validate!]] checks
  every write against."
  (:require
   [malli.core :as mc]
   [malli.util :as mut]
   [metabase-enterprise.http-request.schema :as http-request.schema]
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

(mr/def ::http-action.parameter
  "A typed parameter of an HTTP action, which the server checks a value against before the call. `hidden` with a
  `default` makes a fixed value the caller can't set."
  (into [:multi {:dispatch (fn [parameter] (some-> (when (map? parameter) (:type parameter)) u/qualified-name))}]
        (concat
         (for [[type-name {:keys [value] :as row}] parameter-types]
           [type-name (apply http-action-parameter type-name
                             (concat (limit-entries row true) [[:default {:optional true} value]] (limit-entries row false)))])
         [[::mc/default [:map [:type (into [:enum] (keys parameter-types))]]]])))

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

(mr/def ::http-action
  "The definition of an action of type `http_action`: the entity id of the service it calls, its typed parameters, its
  part of the request and how it reads the response, each key of which replaces its service's."
  [:map {:closed true}
   [:service    ms/NanoIdString]
   [:parameters {:optional true} [:sequential ::http-action.parameter]]
   [:request    ::http-action.request]
   [:response   {:optional true} ::http-request.schema/response]])

(mr/def ::effective-definition
  "What an HTTP action runs: its definition merged with its service's, with the whole request and the names of the
  secrets and variables the request uses."
  [:map {:closed true}
   [:service    ms/NanoIdString]
   [:parameters {:optional true} [:sequential ::http-action.parameter]]
   [:secrets    [:sequential ::http-request.schema/name]]
   [:variables  [:sequential ::http-request.schema/name]]
   [:request    ::http-request.schema/request-template]
   [:response   {:optional true} ::http-request.schema/response]])
