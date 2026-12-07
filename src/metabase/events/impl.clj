(ns metabase.events.impl
  "Provides a very simple Emacs Lisp hook-style events system using Methodical. See
  https://github.com/metabase/metabase/issues/19812 for more information.

  Publish an event, which consists of a [[Topic]] keyword and an event map using [[publish-event!]], 'subscribe' to
  events by writing method implementations of [[publish-event!]].

  On launch, all namespaces starting with `metabase.events.*` will get loaded automatically
  by [[initialize-events!]]."
  (:require
   [clojure.spec.alpha :as s]
   [metabase.config.core :as config]
   [metabase.events.hierarchy :as events.hierarchy]
   [metabase.events.schema :as events.schema]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.methodical.null-cache :as u.methodical.null-cache]
   [metabase.util.methodical.unsorted-dispatcher :as u.methodical.unsorted-dispatcher]
   [methodical.core :as methodical]
   [potemkin :as p]
   [toucan2.core :as t2]))

(p/import-vars
 [events.schema
  event-schema])

(set! *warn-on-reflection* true)

(def Topic
  "Malli schema for an event topic keyword."
  [:and
   qualified-keyword?
   [:fn
    {:error/message "Events should derive from :metabase/event"}
    #(or (events.hierarchy/isa? % :metabase/event)
         (and (config/sidecar-boot-profile?) (= (namespace %) "event")))]])

(s/def ::publish-event-dispatch-value
  (s/and
   (some-fn qualified-keyword? #(= % :default))
   #(not= (namespace %) "event")))

(events.hierarchy/derive! :metabase/lifecycle-event :metabase/event)

(defn- ensure-lifecycle-topic!
  "Have `topic`, that of an event with the `:changes` of rows, derive `:metabase/lifecycle-event`, the topic that a
  consumer of the lifecycle events of every model derives its own from, in place of deriving `:metabase/event`
  directly, and be checked against the lifecycle schema."
  [topic]
  (when-not (events.hierarchy/isa? topic :metabase/lifecycle-event)
    (locking events.hierarchy/hierarchy
      (when-not (events.hierarchy/isa? topic :metabase/lifecycle-event)
        (when (contains? (parents events.hierarchy/hierarchy topic) :metabase/event)
          (events.hierarchy/underive! topic :metabase/event))
        (events.hierarchy/derive! topic :metabase/lifecycle-event))))
  (events.schema/register-lifecycle-topic! topic))

(methodical/defmulti publish-event!
  "'Publish' an event by calling [[publish-event!]] with a [[Topic]] and an `event` map, whose contents vary
  based on their `topic`. These calls return the original `event` object passed in, to support chaining.

    (events/publish-event! :event/database-create {:changes [{:object database}] :user-id api/*current-user-id*})

  'Subscribe' to an event by add a Methodical method implementation. Since this uses
  the [[methodical/do-method-combination]], all multiple method implementations can be called for a single invocation.
  The order is indeterminate, but return value is ignored.

  Don't write method implementations for the event names themselves, e.g. `:event/database-create`, because these will
  stomp on other methods with the same key:

    ;; bad! If someone else writes a method for `:event/database-create`, it will stomp on this
    (methodical/defmethod events/publish-event! :event/database-create
      [topic event]
       ...)

  Instead, derive the event from another key in the event hierarchy, and write a method for that

    ;; Good
    (events/derive! :event/database-create ::events)
    (methodical/defmethod events/publish-event! ::events
      [topic event]
       ...)

  The schema for each event topic are defined in `metabase.events.schema`, makes sure to keep it up-to-date
  if you're working on a new event topic or updating an existing one."
  {:arglists            '([topic event])
   :defmethod-arities   #{2}
   :dispatch-value-spec ::publish-event-dispatch-value}
  :combo
  (methodical/do-method-combination)
  ;; work around https://github.com/camsaul/methodical/issues/97
  :dispatcher
  (u.methodical.unsorted-dispatcher/unsorted-dispatcher
   (fn dispatch-fn [topic event]
     (when (and (map? event) (contains? event :changes))
       (ensure-lifecycle-topic! topic))
     (keyword topic))
   :hierarchy #'events.hierarchy/hierarchy)
  ;; work around https://github.com/camsaul/methodical/issues/98
  :cache
  (u.methodical.null-cache/null-cache))

(methodical/defmethod publish-event! :default
  [_topic _event]
  nil)

(methodical/defmethod publish-event! :around :default
  [topic event]
  (assert (not *compile-files*) "Calls to publish-event! are not allowed in the top level.")
  (let [objects (if (contains? event :changes)
                  (map #(or (:object %) (:previous-object %)) (:changes event))
                  [(:object event)])]
    (log/debugf "Publishing %s event (models and ids): %s"
                (u/colorize :yellow (pr-str topic))
                (pr-str (for [object objects
                              :let [model (t2/model object)]]
                          (cond-> (select-keys object [:id])
                            model
                            (assoc :model model))))))
  (if (and (config/sidecar-boot-profile?)
           (qualified-keyword? topic)
           (= (namespace topic) "event")
           (not (events.hierarchy/isa? topic :metabase/event)))
    (do
      (log/debugf "Skipping %s event with no active subscribers in :sidecar boot profile" (pr-str topic))
      event)
    (do
      (assert (and (qualified-keyword? topic)
                   (events.hierarchy/isa? topic :metabase/event))
              (format "Invalid event topic %s: events must derive from :metabase/event" (pr-str topic)))
      (assert (map? event)
              (format "Invalid event %s: event must be a map." (pr-str event)))
      (try
        (when-let [schema (and (mu/instrument-ns? *ns*) (events.schema/event-schema topic))]
          (mu/validate-throw schema event))
        (when-not (and (contains? event :changes) (empty? (:changes event)))
          (next-method topic event))
        (catch Throwable e
          (throw (ex-info (i18n/tru "Error publishing {0} event: {1}" topic (ex-message e))
                          {:topic topic, :event event}
                          e))))
      event)))

(defn object->metadata
  "Determine metadata, if there is any, for given `object`.
  Expand the object when we need more metadata."
  [object]
  {:cached       (:cached object)
   :ignore_cache (:ignore_cache object)
   ;; the :context key comes from qp middleware:
   ;; [[metabase.query-processor.middleware.process-userland-query/add-and-save-execution-info-xform!]]
   ;; and is important for distinguishing view events triggered when pinned cards are 'viewed'
   ;; when a user opens a collection.
   :context      (:context object)})
