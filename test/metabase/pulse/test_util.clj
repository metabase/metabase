(ns metabase.pulse.test-util
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.pulse.test-util]}}}}}}
  (:require
   [medley.core :as m]
   [metabase.channel.core :as channel]
   [metabase.notification.test-util :as notification.tu]
   [metabase.pulse.db.write :as pulse.db.write]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.pulse.stored :as stored]
   [metabase.test :as mt]
   [metabase.util.recognitum :as u.rec]
   [recognitum.core :as rec])
  (:import
   (metabase.pulse.stored StoredPulse)))

(set! *warn-on-reflection* true)

(def card-name "Test card")

(defn checkins-query-card*
  "Basic query that will return results for an alert"
  [query-map]
  {:name          card-name
   :dataset_query query-map})

(defmacro checkins-query-card [query]
  `(checkins-query-card* (mt/mbql-query ~'checkins ~(merge {:aggregation [["count"]]} query))))

(defn venues-query-card [aggregation-op]
  {:name          card-name
   :dataset_query (mt/mbql-query venues
                    {:aggregation  [[aggregation-op $price]]})})

(defn rasta-id []
  (mt/user->id :rasta))

(defn do-with-site-url!
  [thunk]
  (mt/with-temporary-setting-values [site-url "https://testmb.com"]
    (thunk)))

(defmacro email-test-setup!
  "Macro that ensures test-data is present and will use a fake inbox for emails"
  [& body]
  `(mt/with-fake-inbox
     (do-with-site-url! (fn [] ~@body))))

(defmacro slack-test-setup!
  "Macro that ensures test-data is present and disables sending of all notifications"
  [& body]
  `(with-redefs [channel/send! (constantly :noop)]
     (do-with-site-url! (fn [] ~@body))))

(defmacro with-captured-channel-send-messages!
  [& body]
  `(notification.tu/with-captured-channel-send!
     ~@body))

(def png-attachment
  {:type         :inline
   :content-id   true
   :content-type "image/png"
   :content      java.net.URL})

(def csv-attachment
  {:type         :attachment
   :content-type "text/csv"
   :file-name    "Test card.csv",
   :content      java.net.URL
   :description  "More results for 'Test card'"
   :content-id   false})

(def xls-attachment
  {:type         :attachment
   :file-name    "Test card.xlsx"
   :content-type "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
   :content      java.net.URL
   :description  "More results for 'Test card'"
   :content-id   false})

(defprotocol WrappedFunction
  (input [_])
  (output [_]))

(defn- invoke-with-wrapping
  "Apply `args` to `func`, capturing the arguments of the invocation and the result of the invocation. Store the
  arguments in `input-atom` and the result in `output-atom`."
  [input-atom output-atom func args]
  (swap! input-atom conj args)
  (let [result (apply func args)]
    (swap! output-atom conj result)
    result))

(defn wrap-function
  "Return a function that wraps `func`, not interfering with it but recording it's input and output, which is
  available via the `input` function and `output`function that can be used directly on this object"
  [func]
  (let [input (atom nil)
        output (atom nil)]
    (reify WrappedFunction
      (input [_] @input)
      (output [_] @output)
      clojure.lang.IFn
      (invoke [_ x1]
        (invoke-with-wrapping input output func [x1]))
      (invoke [_ x1 x2]
        (invoke-with-wrapping input output func [x1 x2]))
      (invoke [_ x1 x2 x3]
        (invoke-with-wrapping input output func [x1 x2 x3]))
      (invoke [_ x1 x2 x3 x4]
        (invoke-with-wrapping input output func [x1 x2 x3 x4]))
      (invoke [_ x1 x2 x3 x4 x5]
        (invoke-with-wrapping input output func [x1 x2 x3 x4 x5]))
      (invoke [_ x1 x2 x3 x4 x5 x6]
        (invoke-with-wrapping input output func [x1 x2 x3 x4 x5 x6]))
      (applyTo [_ args]
        (invoke-with-wrapping input output func (vec args))))))

(defn thunk->boolean [{:keys [attachments] :as result}]
  (assoc result :attachments (for [attachment-info attachments]
                               (if (:rendered-info attachment-info)
                                 (update attachment-info
                                         :rendered-info
                                         (fn [ri] (m/map-vals some? ri)))
                                 attachment-info))))

(def test-dashboard
  "A test dashboard with only the :parameters field included, for testing that dashboard filters
  render correctly in Slack messages and emails"
  {:parameters
   [{:name "State",
     :slug "state",
     :id "63e719d0",
     :default ["CA", "NY", "NJ"],
     :type "string/=",
     :sectionId "location"}
    {:name "Quarter and Year",
     :slug "quarter_and_year",
     :id "a6db3d8b",
     :default "Q1-2021"
     :type "date/quarter-year",
     :sectionId "date"}
    ;; Filter without default, should not be included in subscription
    {:name "Product title contains",
     :slug "product_title_contains",
     :id "acd0dfab",
     :type "string/contains",
     :sectionId "string"}]})

(defn- stored-pulse!
  "The sealed stored subscription of `pulse`, a subscription in the API's shape. Throws when a check fails."
  [pulse]
  (u.rec/seal! (stored/stored-pulse-draft (update pulse :cards #(mapv models.pulse/card->ref %))) stored/messages))

(rec/defproven SubscriptionWithoutActor [stored existing]
  rec/checks
  (stored [] (instance? StoredPulse stored))
  (existing [] (or (nil? existing) (map? existing))))

(rec/defproven SubscriptionsWithoutActor [stored]
  rec/checks
  (stored [] (every? #(instance? StoredPulse %) stored)))

(extend-protocol u.rec/Write
  SubscriptionWithoutActor
  (-write! [{::keys [stored existing]}]
    (#'pulse.db.write/write-stored! stored existing))

  SubscriptionsWithoutActor
  (-write! [{::keys [stored]}]
    (models.pulse/create-pulses! (mapv #(#'pulse.db.write/subscription-row % @#'pulse.db.write/create-columns) stored))))

(doseq [model [:model/Pulse :model/PulseCard :model/PulseChannel :model/PulseChannelRecipient]]
  (u.rec/proven-model! model SubscriptionWithoutActor SubscriptionsWithoutActor))

(defn- without-actor!
  "The sealed [[SubscriptionWithoutActor]] of `stored`, a sealed [[StoredPulse]], over `existing`, the hydrated
  existing subscription (nil on create), for a test fixture: the checks of the stored subscription run, and no check of
  an actor's rights."
  [stored existing]
  (u.rec/seal! (assoc (rec/draft SubscriptionWithoutActor) ::stored stored ::existing existing) stored/messages))

(defn create-pulse!
  "Create the subscription `pulse`, in the API's shape, through a write with no actor, and return it. The checks of
  the stored value run; the checks of a user's write do not."
  [{:keys [creator_id] :as pulse}]
  (let [pulse (assoc pulse :creator_id (or creator_id (rasta-id)))]
    (models.pulse/retrieve-pulse (u.rec/write! (without-actor! (stored-pulse! pulse) nil)))))

(defn create-pulses!
  "Create the subscriptions `pulses`, each in the API's shape, in one write with no actor, and return them in order. The
  checks of each stored value run; the checks of a user's write do not."
  [pulses]
  (u.rec/write! (u.rec/seal! (assoc (rec/draft SubscriptionsWithoutActor)
                                    ::stored (mapv #(stored-pulse! (update % :creator_id (fn [id] (or id (rasta-id))))) pulses))
                             stored/messages)))

(defn update-pulse!
  "Write `updates`, a map with the `:id` of a subscription and the columns to change, through a write with no actor,
  and return the updated subscription. `:cards` and `:channels` replace the existing ones when present."
  [{:keys [id cards channels] :as updates}]
  (let [existing (models.pulse/retrieve-pulse id)]
    (u.rec/write! (without-actor!
                   (stored-pulse! (-> (merge (into {} existing) (dissoc updates :cards :channels))
                                      (assoc :cards (or cards (:cards existing))
                                             :channels (or channels (:channels existing)))))
                   existing))
    (models.pulse/retrieve-pulse id)))
