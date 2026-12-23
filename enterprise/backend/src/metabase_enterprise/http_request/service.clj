(ns metabase-enterprise.http-request.service
  "What a write refuses in an HTTP service on its own, whatever its actions: every problem answers `[path message]`, the
  path leading into the service's columns. Also the names a service uses, and why it can't run yet."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.http-request.identity :as http-request.identity]
   [metabase-enterprise.http-request.problems :as problems]
   [metabase-enterprise.http-request.render :as render]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(def ^:private service-namespaces
  "The placeholder namespaces a service may use: none that only a call of one of its actions has."
  #{:variables :secrets :user :request :app :action})

(defn- twice-ignoring-case
  "The names of `names` that another of them repeats ignoring case, sorted and joined, or nil."
  [names]
  (when-let [twice (seq (for [[_ group] (group-by u/lower-case-en names)
                              :when     (< 1 (count group))]
                          (first group)))]
    (str/join ", " (sort twice))))

(defn- call-only-problem
  "The problem at `path` of the placeholders of `request`, a request of one template, that only a call of an action
  has, or nil."
  [path request]
  (when-let [others (seq (sort (for [[ns-key used] (render/template-names request)
                                     :when         (and (seq used) (not (service-namespaces ns-key)))]
                                 (str "{{" (name ns-key) ".*}}"))))]
    [path (tru "A service can''t use {0}: only its actions can." (str/join ", " others))]))

(defn- own-request-problems
  "The problems of the `request` of a service that its schema accepts."
  [{:keys [url headers]}]
  (let [errors (render/request-template-errors {:method "GET" :url url :headers (or headers {})})]
    (concat
     (for [[path message] errors]
       [(into [:request] path) message])
     (when-not errors
       (keep identity
             (cons (call-only-problem [:request :url] {:method "GET" :url url})
                   (for [[k template] headers]
                     (call-only-problem [:request :headers k]
                                        {:method "GET" :url "https://service.example" :headers {k template}})))))
     (when (and (not (contains? errors [:url])) (re-find #"[?#]" url))
       [[[:request :url] (tru "The URL of a service has no query or fragment: its actions add them.")]]))))

(defn service-problems
  "The problems of `service`, a map with the definition columns of an HTTP service (`:secrets`, `:variables`, `:request` and
  `:response`), as `[path message]`."
  [service]
  (let [definition (select-keys service [:secrets :variables :request :response])]
    (or (seq (problems/schema-problems ::http-request.schema/service.definition definition []))
        (concat
         (own-request-problems (:request definition))
         (when (get-in definition [:response :cache])
           (when-let [message (render/write-reason (assoc (:request definition) :method "GET")
                                                   (render/template-names (assoc (:request definition) :method "GET")))]
             [[[:response :cache] message]]))
         (for [k     [:secrets :variables]
               :let  [twice (twice-ignoring-case (map :name (get definition k)))]
               :when twice]
           [[k] (tru "Each name is listed once, ignoring case: {0}." twice)])))))

(defn names
  "The names of the secrets and variables that `service`, as stored, lists or its request uses, and with `usages`, what
  [[metabase-enterprise.http-request.usages/usages]] answers, those its actions use: `{:secrets #{...} :variables
  #{...}}`."
  ([{:keys [request secrets variables]}]
   (let [used (render/template-names (assoc request :method "GET"))]
     {:secrets   (into (set (:secrets used)) (map :name) secrets)
      :variables (into (set (:variables used)) (map :name) variables)}))
  ([service usages]
   (merge-with into
               (names service)
               (update-vals (select-keys (get usages (:entity_id service)) [:secrets :variables]) (comp set keys)))))

(mu/defn setup-reasons :- [:sequential :string]
  "Why a service, or an action of it, can't run yet, in order: the secrets and the variables of `used`, the names it
  uses of the service with `service-eid`, that have no value on this instance by `set-names`, what
  [[metabase-enterprise.http-request.usages/set-names]] answers, a variable named in `defaults` having one; then, for a
  request that sends the user's identity (`sign-identity?`), what keeps this instance from signing it. Empty when it
  can."
  [{:keys [service-eid used defaults sign-identity? set-names]}
   :- [:map {:closed true}
       [:service-eid    ms/NanoIdString]
       [:used           [:map
                         [:secrets   {:optional true} ::http-request.schema/names]
                         [:variables {:optional true} ::http-request.schema/names]]]
       [:defaults       [:set :string]]
       [:sign-identity? [:maybe :boolean]]
       [:set-names      :map]]]
  (let [unset           (fn [kind has-value?]
                          (sort (remove #(or (get-in set-names [kind [service-eid %]]) (has-value? %))
                                        (get used kind))))
        unset-secrets   (unset :secrets (constantly false))
        unset-variables (unset :variables defaults)
        signing-error   (when sign-identity? (http-request.identity/signing-error))]
    (cond-> []
      (seq unset-secrets)   (conj (tru "These secrets aren''t set: {0}." (str/join ", " unset-secrets)))
      (seq unset-variables) (conj (tru "These variables aren''t set: {0}." (str/join ", " unset-variables)))
      signing-error         (conj signing-error))))
