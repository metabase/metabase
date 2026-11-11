(ns metabase.mcp.v2.redaction
  "The current-user half of the v2 MCP read shape: everything a tool must do to a row before
   [[metabase.mcp.v2.projections]] reshapes it. Projections are pure, so the permission-dependent
   work lives here — the app-DB hydration a redaction needs, and the redaction itself. Dashboards,
   notification-backed rows (alerts, migrated subscriptions), and pulse-backed rows (dashboard
   subscriptions) are all covered, on reads and on the rows writes read back.

   Notification hydration is not exposed on its own: a hydrated row carries every recipient, so
   handing one straight to a projection leaks them. [[hydrate-and-redact-notification]] is the way
   in.

   These read `metabase.api.common/*current-user*` (the dashboard side through the model read
   checks) and so must be called as the requesting user; the projections they feed are pure."
  (:require
   [metabase.mcp.db :as mcp.db]
   [metabase.models.interface :as mi]
   [metabase.notification.models :as models.notification]
   [metabase.pulse.core :as pulse]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------- dashboard ----------------------------------------------------

(def ^:private card-describing-viz-keys
  "`:visualization_settings` keys that describe the card rather than the grid slot: its author-written
   title, the warehouse columns it displays and their labels, and click targets naming other entities.
   Layout keys (sizing, container styling) describe the dashboard itself and survive redaction."
  [:card.title :card.description :column_settings :series_settings :click_behavior])

(defn- readable-card?
  "Whether `card`, a dashcard's `:card` or an entry in its `:series`, is a card row the current user can read."
  [card]
  ;; A compiled dry run leaves a card as nil or a bare `{:id}` when it has no row for it, as for a card the user
  ;; cannot read that the dashboard references only as a parameter's values source. A bare map is not a model
  ;; instance, so `mi/can-read?` would throw on it.
  (and (t2/instance-of? :model/Card card) (mi/can-read? card)))

(defn- redact-dashcard
  [dashcard]
  ;; A text, heading or link card has no card, so its mappings and settings are dashboard data and stay.
  (let [hidden-card? (and (:card_id dashcard) (not (readable-card? (:card dashcard))))]
    (cond-> dashcard
      ;; The projection reads an absent `:card` the same way it reads an unhydrated one — as an id
      ;; with no name — so removing it is the whole redaction *for the projection*. The `layout`
      ;; include reads this same dashcard directly, though, and `:visualization_settings` /
      ;; `:parameter_mappings` are stored snapshots that describe the card: the title, the warehouse
      ;; column names it renders, and the field ids its filters are wired to. Leaving them behind
      ;; hands a caller who was just denied the card exactly what the denial withheld, so they go
      ;; with it.
      hidden-card?
      ;; `:parameter_mappings` is emptied rather than removed: it is a required key on a DashboardCard,
      ;; and `dashboard->resolved-params` — which the parameters summary runs over the same row — fails
      ;; its schema when the key is absent.
      (-> (dissoc :card)
          (assoc :parameter_mappings []))

      ;; Guarded on there being something to strip rather than on the key's presence: a dashcard read
      ;; from the app db is a Toucan instance, where `update` on an absent key still writes it back as
      ;; nil and the projection then reports a key the dashcard never had.
      (and hidden-card? (seq (:visualization_settings dashcard)))
      (assoc :visualization_settings
             (not-empty (apply dissoc (:visualization_settings dashcard) card-describing-viz-keys)))

      (seq (:series dashcard))
      (update :series (partial mapv #(cond-> % (not (readable-card? %)) (select-keys [:id])))))))

(defn redact-dashboard
  "`dash`, with its dashcards' `:card` and `:series` populated — by hydration on a saved dashboard,
   by hand on a compiled one — and the cards the current user cannot read reduced to their ids, the
   same collapse the REST dashboard response does."
  [dash]
  (update dash :dashcards (partial mapv redact-dashcard)))

;;; ------------------------------------------------ notification --------------------------------------------------

(defn- payload-readable?
  "Whether the current user may read the notification's payload.
   [[models.notification/current-user-can-read-payload?]] has no `:notification/dashboard` clause
   (its `case` throws on one), and a migrated dashboard row has no payload to check against: no
   payload table stands behind `:payload_id`, and the `:payload` batched hydration only has a
   `:notification/card` branch, so `:payload` hydrates nil. With no dashboard reachable, the check
   is superuser — the one caller who can read every dashboard — mirroring how
   `:notification/system-event` is handled there."
  [notification]
  (if (= :notification/dashboard (:payload_type notification))
    (mi/superuser?)
    (models.notification/current-user-can-read-payload? notification)))

(defn- recipients-hidden?
  "Whether the current user reads `notification`, a card or dashboard notification, only as its creator or a
  recipient, not through its payload, and so sees no recipient lists."
  [notification]
  (and (#{:notification/card :notification/dashboard} (:payload_type notification))
       (not (payload-readable? notification))))

(defn- handler-with-visible-recipients
  "`handler` with `:recipients` the vector of its recipients whose `:user_id` passes `visible?`."
  [visible? handler]
  (update handler :recipients #(filterv (comp visible? :user_id) %)))

(defn- handlers-with-visible-recipients
  "`handlers`, hydrated, as a vector, each with only the recipients `viewer` may see; a nil `viewer` is the current
  user. Reads nothing when `handlers` is empty."
  [viewer handlers]
  (if (empty? handlers)
    []
    (let [visible? (models.notification/handler-recipient-visibility
                    (or viewer (models.notification/current-viewer)) handlers)]
      (mapv #(handler-with-visible-recipients visible? %) handlers))))

(defn redact-notification
  "`notification`, hydrated, with handler recipients redacted for the current user the way
   `/api/pulse` redacts them. A caller who can read the notification only as its creator or
   recipient — not its payload — loses the recipient lists entirely; otherwise individual
   recipients are filtered by [[models.notification/visible-recipient?]]. `viewer` is the current user's
   [[models.notification/current-viewer]]; without it, the filter computes it."
  ([notification]
   (redact-notification nil notification))
  ([viewer notification]
   (if (recipients-hidden? notification)
     (update notification :handlers (partial mapv #(dissoc % :recipients)))
     (update notification :handlers #(handlers-with-visible-recipients viewer %)))))

(defn hydrate-and-redact-notification
  "`notification`, hydrated and recipient-redacted for the current user — the shape
   [[metabase.mcp.v2.projections/notification-row]] takes. `viewer` is as in [[redact-notification]]."
  ([notification]
   (hydrate-and-redact-notification nil notification))
  ([viewer notification]
   (redact-notification viewer (mcp.db/hydrate-notification notification))))

;;; --------------------------------------------------- pulse ------------------------------------------------------

(defn redact-pulse
  "`pulse-row` with recipients and sensitive metadata redacted for the current user, whose
   [[models.notification/current-viewer]] is `viewer`, exactly as `/api/pulse` redacts them."
  [viewer pulse-row]
  (->> pulse-row
       (pulse/maybe-filter-pulse-recipients viewer)
       pulse/maybe-strip-sensitive-metadata))
