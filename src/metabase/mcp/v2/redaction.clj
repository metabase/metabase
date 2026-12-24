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
   [metabase.notification.recipients :as notification.recipients]
   [metabase.pulse.core :as pulse]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------- dashboard ----------------------------------------------------

(def ^:private series-describing-viz-keys
  "`:visualization_settings` keys that describe every card on a dashcard, its series cards included.
   The frontend keys `:series_settings` entries and `:graph.series_order` items by a card's name, alone or followed by
   a column name or breakout value.
   The legacy `:graph.series_labels` lists the cards' names in series order.
   Column settings, additional tooltip columns and click mappings may name columns from any series card's results.
   Click behaviors also name other entities.
   A visualizer dashcard's `:visualization` maps its columns to the cards and columns they come from."
  [:series_settings
   :graph.series_order
   :graph.series_labels
   :graph.tooltip_columns
   :column_settings
   :click_behavior
   :visualization])

(def ^:private card-describing-viz-keys
  "`:visualization_settings` keys that describe the main card rather than the grid slot: its author-written title
   and description, and the [[series-describing-viz-keys]], since it is one of the cards those describe.
   Layout keys (sizing, container styling) describe the dashboard itself and survive redaction."
  (into [:card.title :card.description] series-describing-viz-keys))

(defn- strip-viz-keys
  "The dashcard with the `ks` removed from its `:visualization_settings`, which become nil when nothing is left."
  [dashcard ks]
  ;; Left alone when none of `ks` is there: a dashcard read from the app db is a Toucan instance, where writing an
  ;; absent `:visualization_settings` back as nil makes the projection report a key the dashcard never had.
  (let [settings (:visualization_settings dashcard)]
    (cond-> dashcard
      (some #(contains? settings %) ks)
      (assoc :visualization_settings (not-empty (apply dissoc settings ks))))))

(defn- dashcard-card-rows
  "The `:card` and `:series` entries of `dashcards` that are card rows."
  [dashcards]
  ;; A compiled dry run leaves a card as nil or a bare `{:id}` when it has no row for it, as for a card the user
  ;; cannot read that the dashboard references only as a parameter's values source. A bare map is not a model
  ;; instance, so `mi/can-read?` would throw on it.
  (into [] (comp (mapcat #(cons (:card %) (:series %))) (filter #(t2/instance-of? :model/Card %))) dashcards))

(defn- readable-card?
  "Whether `card`, a dashcard's `:card` or an entry in its `:series`, is a card row among the `readable` ids."
  [readable card]
  (and (t2/instance-of? :model/Card card) (contains? readable (:id card))))

(defn- redact-hidden-series
  "The dashcard with the series cards the current user cannot read reduced to their ids.
   When there are any, the `:parameter_mappings` to them go, since they carry those cards' field ids, and so do the
   [[series-describing-viz-keys]]."
  [dashcard readable]
  (let [hidden-ids (into #{} (comp (remove #(readable-card? readable %)) (keep :id)) (:series dashcard))]
    (if (empty? hidden-ids)
      dashcard
      ;; The settings go whole rather than entry by entry: what names a hidden card follows the frontend's key and
      ;; column formats, and a readable card losing its series styling in a read is the cheaper mistake.
      (-> dashcard
          (update :series (partial mapv #(cond-> % (hidden-ids (:id %)) (select-keys [:id]))))
          (cond-> (some (comp hidden-ids :card_id) (:parameter_mappings dashcard))
            (update :parameter_mappings (partial into [] (remove (comp hidden-ids :card_id)))))
          (strip-viz-keys series-describing-viz-keys)))))

(defn- redact-dashcard
  [readable dashcard]
  ;; A text, heading or link card has no card, so its mappings and settings are dashboard data and stay.
  (let [hidden-card? (and (:card_id dashcard) (not (readable-card? readable (:card dashcard))))]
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
          (assoc :parameter_mappings [])
          (strip-viz-keys card-describing-viz-keys))

      (seq (:series dashcard))
      (redact-hidden-series readable))))

(defn readable-card-ids
  "The ids of the cards on `dash`'s dashcards that the current user can read, which [[redact-dashboard]] keeps.
   Its dashcards' `:card` and `:series` must be populated, as for [[redact-dashboard]]."
  [dash]
  (into #{} (map :id) (mi/readable (dashcard-card-rows (:dashcards dash)))))

(defn redact-dashboard
  "The dashboard `dash`, with the cards the current user cannot read reduced to their ids.
   Its dashcards' `:card` and `:series` must be populated, by hydration on a saved dashboard and by hand on a
   compiled one.
   The stored settings and filter mappings that describe a hidden card are removed with it."
  [dash]
  (let [readable (readable-card-ids dash)]
    (update dash :dashcards (partial mapv #(redact-dashcard readable %)))))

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

(defn redact-notification
  "`notification`, hydrated, with handler recipients redacted for the current user the way
   `/api/pulse` redacts them. A caller who can read the notification only as its creator or
   recipient — not its payload — loses the recipient lists entirely; otherwise individual
   recipients pass through [[notification.recipients/visible-notifications]]. `viewer` is the current user's
   [[models.notification/current-viewer]]; without it, the filter computes it."
  ([notification]
   (redact-notification nil notification))
  ([viewer notification]
   (if (recipients-hidden? notification)
     (update notification :handlers (partial mapv #(dissoc % :recipients)))
     (first (notification.recipients/visible-notifications (or viewer (models.notification/current-viewer))
                                                           [notification])))))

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
