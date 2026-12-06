(ns metabase.metabot.toolkit.dashboard-ops
  "The pure core of the dashboard write tools: fold an ordered list of editor operations over a
   hydrated dashboard and return the payload
   [[metabase.dashboards.write/update-dashboard!]] saves — `{:dashcards :tabs :parameters}`.

   No I/O. Everything the ops need about cards, tables, or fields is resolved by the caller and
   passed in, which is what lets a dry run reuse this untouched and lets the whole op grammar be
   tested against plain maps.

   New dashcards and tabs carry caller-supplied negative ids, the same temp-id convention the
   frontend editor sends to `PUT /api/dashboard/:id`: `u/row-diff` treats them as creates, and
   `do-update-tabs!` rewrites each dashcard's `dashboard_tab_id` once the real tab rows exist.

   Op methods validate, then compose the row primitives in the State algebra section; those
   primitives are the only code that touches the `:dashcards`/`:tabs`/`:parameters` vectors.

   An invalid op throws an `ex-info` whose data holds an error code from [[errors]] under `::error`.
   The data also holds the values that explain the error, and the failing op's `:op-index` and `:op-name`.
   This namespace words no errors: each tool turns that data into text for its own model."
  (:require
   [clojure.set :as set]
   [malli.error :as me]
   [metabase.dashboards.autoplace :as autoplace]
   [metabase.dashboards.models.dashboard-card :as dashboard-card]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.parameter :as lib.schema.parameter]
   [metabase.metabot.toolkit.dashboard-op-schema :as dashboard-op-schema]
   [metabase.parameters.mapping-targets :as mapping-targets]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------- Errors -------------------------------------------------------

(def errors
  "Every error code the dashboard op tools throw, mapped to the schema of the values that explain it.
   That is [[compile-ops]], and the save checks in [[metabase.metabot.toolkit.dashboard-write]].
   Values from an op have the types [[dashboard-op-schema/op-schema]] gives them, or `:any` where it leaves them open.
   Values read from the dashboard have their types.
   Errors thrown while checking or applying an op also carry `:op-index` (0-based) and `:op-name` (as sent, or nil).
   The `:cards-without-tab`, `:overlapping-cards` and `:past-grid-edge` checks run after the last op.
   The `:invalid-payload` check covers the whole save, sent ops or not.
   So those errors carry neither."
  {:invalid-op                         [:map {:closed true} [:explanation :any]]
   :invalid-payload                    [:map {:closed true} [:explanation :any]]
   :duplicate-new-id                   [:map {:closed true} [:id :int]]
   :unknown-dashcard                   [:map {:closed true} [:dashcard-id :int]]
   :unknown-card                       [:map {:closed true} [:card-id :any]]
   :unknown-tab                        [:map {:closed true} [:tab-id :int]]
   :no-free-space                      [:map {:closed true} [:tab-id [:maybe :int]]]
   :link-needs-url-or-entity           [:map {:closed true}]
   :unpatchable-key                    [:map {:closed true} [:key :string] [:use-op :string]]
   :unknown-patch-key                  [:map {:closed true} [:key :string]]
   :tab-index-out-of-range             [:map {:closed true} [:index :int] [:tab-count :int]]
   :cards-without-tab                  [:map {:closed true} [:dashcard-ids [:sequential :int]]]
   :overlapping-cards                  [:map {:closed true} [:dashcard-ids [:sequential :int]]]
   :past-grid-edge                     [:map {:closed true} [:dashcard-id :int] [:col :int] [:size-x :int]]
   :unknown-parameter                  [:map {:closed true} [:parameter-id :string]]
   :parameter-exists                   [:map {:closed true} [:parameter-id :string]]
   :set-and-cleared                    [:map {:closed true} [:field :string]]
   :conflicting-parameter-destinations [:map {:closed true}]
   :missing-parameter-destination      [:map {:closed true}]
   :parameter-index-out-of-range       [:map {:closed true} [:index :int] [:parameter-count :int]]
   :field-not-exposed                  [:map {:closed true}
                                        [:dashcard-id :int] [:field-id :int] [:parameter-id :string]]
   :no-card-behind-dashcard            [:map {:closed true} [:dashcard-id :int]]
   :mapping-card-not-on-dashcard       [:map {:closed true} [:dashcard-id :int] [:card-id :int]]
   :unknown-template-tag               [:map {:closed true}
                                        [:card-id :int] [:tag :string] [:tags [:sequential :string]]]
   :unwireable-tag                     [:map {:closed true}
                                        [:tag :string] [:tag-type :string] [:wireable-tags [:sequential :string]]]
   :unknown-text-tag                   [:map {:closed true}
                                        [:target :any] [:dashcard-id :int] [:placeholders [:sequential :string]]]
   :unresolved-target                  [:map {:closed true} [:target :any] [:card-id :int] [:parameter-id :string]]
   :missing-wire-target                [:map {:closed true}]})

(defn fail!
  "Throw the error `code` from [[errors]], with `data` holding the values that explain it.
   An unknown code, or data that breaks the code's schema, throws a plain `ex-info` instead.
   That is a bug in the caller, and no tool words it as a teaching error."
  ([code] (fail! code {}))
  ([code data]
   ;; Not `assert`: an AssertionError is not an Exception, so MCP's registry would not sanitize it.
   (when-not (contains? errors code)
     (throw (ex-info (str "Unknown dashboard op error code " code) {:code code})))
   (when-not (mr/validate (get errors code) data)
     (throw (ex-info (str "Data for dashboard op error " code " does not match its schema")
                     {:code code, :data data})))
   (throw (ex-info (str "Invalid dashboard op: " (name code))
                   (assoc data ::error code)))))

(defn error-data
  "The data of `e` when it is an invalid-op error from [[compile-ops]], else nil.
   The error code is under `::error`, and [[errors]] lists the rest."
  [e]
  (let [data (ex-data e)]
    (when (::error data)
      data)))

;; No local size table: `autoplace`'s `[cards display-type]` arity already merges
;; `dashboards.constants/default-card-size` with the per-display entry in `card-size-defaults`,
;; which covers :heading (full-width × 1), :text, :link, :iframe, and :action. That table is kept
;; in sync with the frontend grid; a second copy here would drift.

;;; ------------------------------------------------- State --------------------------------------------------------

(defn- init-state
  "Working state for the fold: dashcards/tabs/parameters as vectors in save order, plus the
   caller-supplied `{card-id card}` map. Card metadata rides in state rather than being fetched,
   which is what keeps this namespace pure — it is needed for a new card's default size and,
   later, for parameter wiring."
  [current cards]
  {:dashcards  (vec (:dashcards current))
   :tabs       (vec (:tabs current))
   :parameters (vec (:parameters current))
   ::cards     cards
   ::placed    {}})

(defn- mark-placed
  "Record that an op gave the dashcard `id` its `:position` or its `:size`, for [[settle-layout]].
   A position outranks a size, so a card moved and then resized keeps its place."
  [state id how]
  (update-in state [::placed id] #(if (= :position %) % how)))

(defn- shown-tab
  "The id of the tab a dashcard with `tab-id` shows on, which for a nil `tab-id` is the dashboard's first tab, if any."
  [state tab-id]
  ;; The save puts a card with no tab on the sole tab, and [[check-tab-coverage!]] refuses one when there are more.
  (or tab-id (:id (first (:tabs state)))))

(defn- card-display
  "The display type keyword driving a new dashcard's default size; `:table` when the card is
   unknown, which only affects the default and never correctness."
  [state card-id]
  (keyword (or (:display (get (::cards state) card-id)) "table")))

;;; --------------------------------------------- State algebra ----------------------------------------------------

;;; `coll` is one of the three collection keys — :dashcards, :tabs, :parameters — each a vector of
;;; :id-keyed maps in save order. These primitives are the only functions that write those keys;
;;; op methods validate, then compose them.

(defn- find-row
  "The row in `(get state coll)` whose `:id` is `id`, or nil."
  [state coll id]
  (u/seek #(= id (:id %)) (get state coll)))

(defn- insert-row
  "Append `row` to `(get state coll)`, preserving save order."
  [state coll row]
  (update state coll conj row))

(defn- update-row
  "Replace the row with `id` by `(f row)`; every other row and the order are untouched."
  [state coll id f]
  (update state coll (partial mapv #(if (= id (:id %)) (f %) %))))

(defn- remove-row
  "Drop the row with `id`, preserving the order of the rest.
   A dashcard also loses the mark [[mark-placed]] gave it."
  [state coll id]
  (cond-> (update state coll (partial filterv #(not= id (:id %))))
    ;; A later op in the call may reuse a removed card's new id, and the new card must not inherit the mark.
    (= :dashcards coll) (update ::placed dissoc id)))

(defn- move-row
  "Move the row with `id` so it sits at `index` among the remaining rows.
   Nil when `index` is not an integer in `[0, count-after-removal]`."
  [state coll id index]
  (let [row   (find-row state coll id)
        rest* (filterv #(not= id (:id %)) (get state coll))]
    (when (and (integer? index) (<= 0 index (count rest*)))
      (assoc state coll (vec (concat (subvec rest* 0 index) [row] (subvec rest* index)))))))

(defn- map-rows
  "Replace every row by `(f row)`, order preserved."
  [state coll f]
  (update state coll (partial mapv f)))

(defn- check-new-id!
  "A new dashcard or tab id must be unused in this batch.
   The op schema already makes it a negative integer."
  [state id]
  (when (some #(= id (:id %)) (concat (:dashcards state) (:tabs state)))
    (fail! :duplicate-new-id {:id id})))

(defn- resolve-dashcard!
  "The existing dashcard `id` names, or an error."
  [state id]
  (or (find-row state :dashcards id)
      (fail! :unknown-dashcard {:dashcard-id id})))

(defn- check-tab-id!
  "A dashcard's target tab must be one of this dashboard's tabs — including a tab added earlier in
   this batch under its negative id. nil means no tab, which stays legal."
  [state tab-id]
  (when (and (some? tab-id) (not (find-row state :tabs tab-id)))
    (fail! :unknown-tab {:tab-id tab-id})))

;;; ---------------------------------------------- Placement -------------------------------------------------------

(defn- placement
  "The `{:row :col :size_x :size_y}` for a new dashcard of `display-type` (a keyword such as
   `:table`, `:heading`, `:iframe`). Explicit `position`/`size` win; an omitted size comes from
   the display type's default and an omitted position autoplaces against the cards already on
   the target tab."
  [state {:keys [position size]} tab-id display-type]
  (let [siblings   (filterv #(= (shown-tab state tab-id) (shown-tab state (:dashboard_tab_id %))) (:dashcards state))
        ;; The display's default size, from `dashboards.constants` via the 2-arity. Resolved
        ;; against no siblings so it always yields a size — the search below can come up empty on
        ;; a full tab, and the default size must not vanish with it.
        default    (autoplace/get-position-for-new-dashcard [] display-type)
        size_x     (or (:size_x size) (:size_x default))
        size_y     (or (:size_y size) (:size_y default))]
    (if position
      {:row (:row position) :col (:col position) :size_x size_x :size_y size_y}
      ;; Re-run placement at the caller's size — the default-size slot may not fit it.
      (let [placed (autoplace/get-position-for-new-dashcard
                    siblings size_x size_y autoplace/default-grid-width)]
        (when-not placed
          (fail! :no-free-space {:tab-id tab-id}))
        {:row (:row placed) :col (:col placed) :size_x size_x :size_y size_y}))))

;;; ---------------------------------------------- Domain helpers --------------------------------------------------

(defn- upsert-mapping
  "Add or replace `dc`'s parameter mapping for `parameter-id`, pointing at `target`. `:card_id`
   comes from the dashcard — nil for a virtual card, which is what a `[:text-tag …]` mapping stores."
  [dc parameter-id target]
  (update dc :parameter_mappings
          (fn [ms]
            (conj (filterv #(not= parameter-id (:parameter_id %)) (vec ms))
                  {:parameter_id parameter-id
                   :card_id      (:card_id dc)
                   :target       target}))))

(defn- drop-mapping
  "Remove `dc`'s parameter mapping for `parameter-id`. An absent, nil, or empty
   `:parameter_mappings` is left exactly as it was — writing the key, or rewriting a legacy
   nil as [], would make an untouched dashcard register as changed in `update-dashboard!`'s
   row diff."
  [dc parameter-id]
  (cond-> dc
    (seq (:parameter_mappings dc))
    (update :parameter_mappings (partial filterv #(not= parameter-id (:parameter_id %))))))

(defn- add-inline-parameter
  "Place `parameter-id` inline on `dc`; adding an id already present is a no-op."
  [dc parameter-id]
  (update dc :inline_parameters
          (fn [ps] (vec (distinct (conj (vec ps) parameter-id))))))

(defn- drop-inline-parameter
  "Remove `parameter-id` from `dc`'s inline placements. An absent, nil, or empty
   `:inline_parameters` is left exactly as it was, for the same row-diff reason as
   [[drop-mapping]]."
  [dc parameter-id]
  (cond-> dc
    (seq (:inline_parameters dc))
    (update :inline_parameters (partial filterv #(not= parameter-id %)))))

(defn- clear-inline-parameters
  "Drop every inline placement from `dc`, leaving the key absent. Exactly one dashcard may place a
   given parameter: `cleanup-orphaned-inline-parameters!` deletes the parameter from the dashboard
   as soon as any dashcard placing it is deleted, so a second claimant takes the first one's filter
   down with it."
  [dc]
  (dissoc dc :inline_parameters))

(defn- insert-dashcard
  "Insert a new dashcard: check `(:id op)` is a fresh negative id, place it on
   `(:dashboard_tab_id base)` — a tab on this dashboard — honoring `op`'s position/size with
   `display`'s default size, and append `base` merged with the placement."
  [state op base display]
  (check-new-id! state (:id op))
  (check-tab-id! state (:dashboard_tab_id base))
  (cond-> (insert-row state :dashcards
                      (merge base (placement state op (:dashboard_tab_id base) display)))
    (:position op) (mark-placed (:id op) :position)))

;;; ------------------------------------------------- Ops ----------------------------------------------------------

(defmulti ^:private apply-op
  "Apply one op to the working state. Dispatches on the op's `:op` string."
  {:arglists '([state op])}
  (fn [_state op] (:op op)))

(defmethod apply-op "add_card"
  [state {:keys [id card_id tab series inline_parameters] :as op}]
  (insert-dashcard state op
                   (merge {:id                 id
                           :card_id            card_id
                           :dashboard_tab_id   tab
                           :parameter_mappings []}
                          (when (seq series) {:series (mapv (fn [cid] {:id cid}) series)})
                          (when (seq inline_parameters) {:inline_parameters (vec inline_parameters)}))
                   (card-display state card_id)))

;;; ---------------------------------------------- Virtual dashcards -------------------------------------------------

(defn- virtual-dashcard
  "A dashcard with no backing card. `display` is the virtual display type and `extras` its
   display-specific settings, both handed to [[dashboard-card/virtual-card-settings]] so this
   compiler and the frontend agree on the shape."
  [state op display extras]
  (insert-dashcard state op
                   (merge {:id                     (:id op)
                           :dashboard_tab_id       (:tab op)
                           :parameter_mappings     []
                           :visualization_settings (dashboard-card/virtual-card-settings display extras)}
                          (when (seq (:inline_parameters op))
                            {:inline_parameters (vec (:inline_parameters op))}))
                   (keyword display)))

(defmethod apply-op "add_text"
  [state {:keys [markdown] :as op}]
  (virtual-dashcard state op "text" {:text markdown}))

(defmethod apply-op "add_heading"
  [state {:keys [text] :as op}]
  (virtual-dashcard state op "heading" {:text text}))

(defmethod apply-op "add_link"
  [state {:keys [url entity] :as op}]
  (when (= (some? url) (some? entity))
    (fail! :link-needs-url-or-entity))
  (virtual-dashcard state op "link"
                    {:link (if url
                             {:url url}
                             {:entity {:model (:type entity) :id (:id entity)}})}))

(defmethod apply-op "add_iframe"
  [state {:keys [src] :as op}]
  (virtual-dashcard state op "iframe" {:iframe src}))

(defmethod apply-op "add_action"
  [state {:keys [id action_id label display] :as op}]
  (insert-dashcard state op
                   {:id                 id
                    :action_id          action_id
                    :dashboard_tab_id   (:tab op)
                    :parameter_mappings []
                    ;; the frontend keys off `:virtual_card` to recognize an action dashcard, so an
                    ;; action carries the same wrapper as the other card-less dashcards
                    :visualization_settings
                    (dashboard-card/virtual-card-settings
                     "action"
                     (cond-> {:actionDisplayType (or display "button")}
                       label (assoc "button.label" label)))}
                   :action))

(defmethod apply-op "duplicate_card"
  [state {:keys [id dashcard_id tab] :as op}]
  ;; also checked inside insert-dashcard; the explicit call keeps a bad new id reported ahead of a
  ;; bad source dashcard
  (check-new-id! state id)
  (let [source (resolve-dashcard! state dashcard_id)
        tab-id (if (contains? op :tab) tab (:dashboard_tab_id source))]
    ;; The clone keeps its wiring but not the placement, so the filter stays on the card the user
    ;; put it on. The editor instead mints a fresh copy of each inline parameter; this grammar has
    ;; `add_parameter` + `move_parameter` for that, so cloning one implicitly would be an
    ;; unrequested dashboard-level edit under an id the caller never chose.
    (insert-dashcard state
                     (assoc op :size {:size_x (:size_x source) :size_y (:size_y source)})
                     (-> source
                         (dissoc :id :row :col :size_x :size_y :dashboard_tab_id
                                 :created_at :updated_at :card :entity_id)
                         clear-inline-parameters
                         (merge {:id id :dashboard_tab_id tab-id}))
                     (card-display state (:card_id source)))))

;;; ------------------------------------------------- Edit ops ------------------------------------------------------

(def ^:private patch-rejected-keys
  "Layout and identity keys `patch_dashcard` refuses, mapped to the op that owns them. A patch is a
   content merge; silently dropping one would let a caller believe a move or replace took effect.
   `:id` has no owning op — it is caught generically by the [[patchable-keys]] allowlist."
  {:row              "move"
   :col              "move"
   :dashboard_tab_id "move"
   :size_x           "resize"
   :size_y           "resize"
   :card_id          "replace_card"
   :action_id        "replace_card"
   :series           "set_series"})

(def ^:private patchable-keys
  "The dashcard content keys a patch may carry. An existing dashcard's update allowlists these
   anyway, but a new (negative-id) dashcard is inserted with an open schema, so an unlisted key
   would reach the DB as a raw error — reject it here instead, symmetrically for both."
  #{:visualization_settings :parameter_mappings :inline_parameters})

(defmethod apply-op "replace_card"
  [state {:keys [dashcard_id card_id]}]
  (resolve-dashcard! state dashcard_id)
  (update-row state :dashcards dashcard_id
              ;; `:card` is the hydrated row of the card being replaced. Dropping it is what makes the dry
              ;; run honest: the projection prefers `:card` over `:card_id`, so leaving the old one would
              ;; report the replace as a no-op while the real save reads back the new card.
              #(-> (assoc % :card_id card_id
                          :series []
                          :parameter_mappings []
                          :visualization_settings {})
                   (dissoc :card))))

(defmethod apply-op "move"
  [state {:keys [dashcard_id tab position] :as op}]
  (let [dc     (resolve-dashcard! state dashcard_id)
        tab-id (if (contains? op :tab) tab (:dashboard_tab_id dc))]
    (when (contains? op :tab)
      (check-tab-id! state tab))
    (cond-> (update-row state :dashcards dashcard_id
                        (fn [dc]
                          (merge dc
                                 {:dashboard_tab_id tab-id}
                                 (if position
                                   {:row (:row position) :col (:col position)}
                                   ;; autoplace against the other cards on the tab: the card being moved is
                                   ;; not its own sibling, or the search can never return the slot it holds
                                   (select-keys (placement (update state :dashcards
                                                                   (partial filterv #(not= dashcard_id (:id %))))
                                                           {:size (select-keys dc [:size_x :size_y])}
                                                           tab-id
                                                           :table)
                                                [:row :col])))))
      position       (mark-placed dashcard_id :position)
      ;; Autoplace chose the slot, so an earlier op's mark no longer says where the card belongs.
      (not position) (update ::placed dissoc dashcard_id))))

(defmethod apply-op "resize"
  [state {:keys [dashcard_id size]}]
  (resolve-dashcard! state dashcard_id)
  (-> (update-row state :dashcards dashcard_id #(merge % (select-keys size [:size_x :size_y])))
      (mark-placed dashcard_id :size)))

(defmethod apply-op "remove"
  [state {:keys [dashcard_id]}]
  (resolve-dashcard! state dashcard_id)
  (remove-row state :dashcards dashcard_id))

(defmethod apply-op "set_series"
  [state {:keys [dashcard_id card_ids]}]
  (let [dc      (resolve-dashcard! state dashcard_id)
        removed (into #{} (comp (keep :id) (remove (set card_ids))) (:series dc))]
    ;; A mapping left on a removed series card would filter a card the dashcard no longer shows, as replace_card avoids.
    (update-row state :dashcards dashcard_id
                #(cond-> (assoc % :series (mapv (fn [cid] {:id cid}) card_ids))
                   (and (seq removed) (seq (:parameter_mappings %)))
                   (update :parameter_mappings (partial filterv (fn [m] (not (contains? removed (:card_id m))))))))))

(defn- coerce-target
  "Keywordize the clause heads of a raw JSON `target` — `[\"dimension\", [\"template-tag\", \"x\"]]`
   arrives as strings throughout, and the mapping schema wants keyword heads. Only position 0 of each
   nested vector is a head; every other element (tag names, column names, ids, options maps) is data
   and passes through untouched."
  [x]
  (if (and (sequential? x) (string? (first x)))
    (into [(keyword (first x))] (map coerce-target) (rest x))
    x))

(defn- decoded-target
  "The raw JSON `target` normalized as a saved mapping's target is, or with only its clause heads keywordized when it
   is too malformed to normalize."
  [target]
  (let [target (coerce-target (vec target))]
    (try
      (lib/normalize ::lib.schema.parameter/target target)
      (catch Exception _
        target))))

(defn- resolve-parameter!
  [state id]
  (or (find-row state :parameters id)
      (fail! :unknown-parameter {:parameter-id id})))

(defn- patched-mapping
  "`mapping` as `dc` would store it: the three keys a mapping has, its target decoded, and its card filled in from the
   dashcard when it names none."
  [dc mapping]
  ;; A patched mapping arrives as raw JSON, so its target's clause heads are strings ("dimension", "field") where the
  ;; mapping schema wants keywords, the same coercion `wire_parameter` does. The query processor applies a mapping
  ;; only when its card_id is the card being run, and nothing fills one in later, so a mapping without one would
  ;; never filter anything.
  (cond-> (-> (select-keys mapping [:parameter_id :card_id :target])
              (update :target decoded-target))
    (nil? (:card_id mapping)) (assoc :card_id (:card_id dc))))

(defn- check-patched-mapping!
  "Throws unless `mapping`, the patch's mapping at `idx` as [[patched-mapping]] shapes it, is one the save accepts,
   for a parameter on the dashboard and a card `dc` shows."
  [state dc idx mapping]
  (when-let [explanation (mr/explain ::parameters.schema/parameter-mapping mapping)]
    ;; Placed at the mapping's path in the op, as the op schema's own errors are, so a patch with several mappings
    ;; says which one failed.
    (fail! :invalid-op {:explanation {:patch {:parameter_mappings (assoc (vec (repeat idx nil))
                                                                         idx (me/humanize explanation))}}}))
  (resolve-parameter! state (:parameter_id mapping))
  ;; The save would otherwise filter the primary card for a mapping that names a card the dashcard doesn't show.
  (when (and (:card_id mapping)
             (not (contains? (into #{(:card_id dc)} (keep :id) (:series dc)) (:card_id mapping))))
    (fail! :mapping-card-not-on-dashcard {:dashcard-id (:id dc), :card-id (:card_id mapping)})))

(defmethod apply-op "patch_dashcard"
  [state {:keys [dashcard_id patch]}]
  (let [dc (resolve-dashcard! state dashcard_id)]
    (doseq [k (keys patch)]
      (cond
        (contains? patch-rejected-keys k)
        (fail! :unpatchable-key {:key (name k), :use-op (get patch-rejected-keys k)})

        (not (contains? patchable-keys k))
        (fail! :unknown-patch-key {:key (if (or (keyword? k) (string? k)) (name k) (pr-str k))})))
    (let [mappings (when (contains? patch :parameter_mappings)
                     (mapv (partial patched-mapping dc) (:parameter_mappings patch)))
          stored   (into #{} (map (partial patched-mapping dc)) (:parameter_mappings dc))]
      ;; Only new or changed mappings are checked. The patch replaces the whole list, so a stale stored mapping sent
      ;; back unchanged would otherwise block an unrelated edit.
      (doseq [[idx m] (map-indexed vector mappings)
              :when   (not (contains? stored m))]
        (check-patched-mapping! state dc idx m))
      (update-row state :dashcards dashcard_id
                  (fn [dc]
                    (cond-> (merge dc (dissoc patch :visualization_settings :parameter_mappings))
                      (contains? patch :visualization_settings)
                      (update :visualization_settings merge (:visualization_settings patch))

                      mappings
                      (assoc :parameter_mappings mappings)))))))

;;; -------------------------------------------------- Tab ops ------------------------------------------------------

(defn- resolve-tab!
  [state id]
  (or (find-row state :tabs id)
      (fail! :unknown-tab {:tab-id id})))

(defn- next-temp-id
  "A negative id not yet used by any dashcard or tab in the working state. Ops that clone a whole
   tab mint ids for the copies rather than making the caller enumerate them."
  [state]
  (dec (reduce min 0 (map :id (concat (:dashcards state) (:tabs state))))))

(defmethod apply-op "add_tab"
  [state {:keys [id name]}]
  (check-new-id! state id)
  (insert-row state :tabs {:id id :name name}))

(defmethod apply-op "rename_tab"
  [state {:keys [tab_id name]}]
  (resolve-tab! state tab_id)
  (update-row state :tabs tab_id #(assoc % :name name)))

(defmethod apply-op "move_tab"
  [state {:keys [tab_id index]}]
  (resolve-tab! state tab_id)
  (or (move-row state :tabs tab_id index)
      (fail! :tab-index-out-of-range {:index index, :tab-count (count (:tabs state))})))

(defmethod apply-op "duplicate_tab"
  [state {:keys [id tab_id]}]
  (check-new-id! state id)
  (let [source (resolve-tab! state tab_id)
        cards  (filterv #(= tab_id (:dashboard_tab_id %)) (:dashcards state))
        state  (insert-row state :tabs {:id id :name (:name source)})]
    (reduce (fn [st card]
              (let [copy-id (next-temp-id st)
                    how     (get-in st [::placed (:id card)])]
                ;; The tab is copied before [[settle-layout]] runs, so each copy carries its card's mark, and the copy
                ;; settles the way the source tab does.
                (cond-> (insert-row st :dashcards
                                    (-> card
                                        (dissoc :created_at :updated_at :card)
                                        clear-inline-parameters
                                        (assoc :id copy-id
                                               :dashboard_tab_id id)))
                  how (mark-placed copy-id how))))
            state
            cards)))

(defmethod apply-op "remove_tab"
  [state {:keys [tab_id]}]
  (resolve-tab! state tab_id)
  (let [doomed (map :id (filter #(= tab_id (:dashboard_tab_id %)) (:dashcards state)))]
    (reduce (fn [st dc-id] (remove-row st :dashcards dc-id))
            (remove-row state :tabs tab_id)
            doomed)))

(defn- check-tab-coverage!
  "`update-dashboard!` requires every dashcard to name a tab once a dashboard has more than one —
   with exactly one tab it back-fills a nil `dashboard_tab_id` itself — and its own error is
   opaque. Reject the 2+ tab case here, naming the offending cards."
  [{:keys [tabs dashcards] :as state}]
  (when (< 1 (count tabs))
    (when-let [orphans (not-empty (filterv #(nil? (:dashboard_tab_id %)) dashcards))]
      (fail! :cards-without-tab {:dashcard-ids (mapv :id orphans)})))
  state)

;;; ------------------------------------------------- Layout -------------------------------------------------------

(defn- bottom
  [dc]
  (+ (:row dc) (:size_y dc)))

(defn- overlap?
  [a b]
  (and (< (:col a) (+ (:col b) (:size_x b)))
       (< (:col b) (+ (:col a) (:size_x a)))
       (< (:row a) (bottom b))
       (< (:row b) (bottom a))))

(defn- push-below
  "`dc` moved down until it overlaps none of `settled`."
  [settled dc]
  (if-let [hits (seq (filter (partial overlap? dc) settled))]
    (recur settled (assoc dc :row (apply max (map bottom hits))))
    dc))

(defn- check-placements!
  "Throws when a card in `dcs`, all on one tab, that an op placed runs past the grid's right edge, or when two cards
   given positions overlap.
   `placed` is as [[settle-tab]] takes it."
  [placed dcs]
  (doseq [{:keys [id col size_x]} (filter (comp placed :id) dcs)
          :when (< autoplace/default-grid-width (+ col size_x))]
    (fail! :past-grid-edge {:dashcard-id id, :col col, :size-x size_x}))
  (let [positioned (filterv (comp #{:position} placed :id) dcs)]
    (when-let [pair (first (for [[i a] (map-indexed vector positioned)
                                 b     (drop (inc i) positioned)
                                 :when (overlap? a b)]
                             [(:id a) (:id b)]))]
      (fail! :overlapping-cards {:dashcard-ids pair}))))

(defn- settle-tab
  "The new rows of the dashcards in `dcs`, all on one tab, that must move down, as `{id row}`.
   `placed` maps the id of each card an op placed to `:position` or `:size`, as [[mark-placed]] records it.
   Cards given a position stay where they are.
   Resized cards settle next, then the rest, each group in reading order.
   A resized card moves below whatever settled card it overlaps.
   Any other card moves only when it overlaps a placed card or a card that moved, and then it moves below every
   settled card it overlaps.
   So a pushed card pushes the cards it lands on in turn, and two cards that already overlapped stay as they were
   unless something pushes one of them."
  [placed dcs]
  (let [{positioned :position resized :size others nil} (group-by (comp placed :id) dcs)
        in-reading-order (partial sort-by (juxt :row :col))]
    (peek
     (reduce (fn [[settled disturbed moved] dc]
               (let [placed?    (contains? placed (:id dc))
                     settled-dc (if (or placed? (some (partial overlap? dc) disturbed))
                                  (push-below settled dc)
                                  dc)
                     moved?     (not= (:row dc) (:row settled-dc))]
                 [(conj settled settled-dc)
                  (cond-> disturbed (or placed? moved?) (conj settled-dc))
                  (cond-> moved moved? (assoc (:id dc) (:row settled-dc)))]))
             [(vec positioned) (vec positioned) {}]
             (concat (in-reading-order resized) (in-reading-order others))))))

(defn- settle-layout
  "Push down the cards that a card an op placed now covers, as the dashboard editor does, and record under
   `::pushed` the ids of the stored dashcards that moved, in save order.
   Only tabs holding a card an op placed are settled, and there only the cards a placed card reaches move.
   A layout that already overlaps stays as it was elsewhere, so adding a tab or editing a filter doesn't rearrange it.
   A duplicated tab's copies carry their cards' marks, so they settle as the source tab does."
  [{:keys [dashcards] :as state}]
  (let [tab-of      #(shown-tab state (:dashboard_tab_id %))
        ;; A card an op placed and a later op removed is gone.
        placed      (select-keys (::placed state) (map :id dashcards))
        placed-tabs (into #{} (comp (filter (comp placed :id)) (map tab-of)) dashcards)
        ;; `contains?`, as a dashboard without tabs keeps its cards under the tab nil.
        by-tab      (vals (group-by tab-of (filter #(contains? placed-tabs (tab-of %)) dashcards)))
        _           (run! (partial check-placements! placed) by-tab)
        rows        (into {} (mapcat (partial settle-tab placed)) by-tab)]
    (-> state
        (map-rows :dashcards #(if-let [row (get rows (:id %))] (assoc % :row row) %))
        (assoc ::pushed (into [] (comp (map :id) (filter #(and (pos-int? %) (contains? rows %)))) dashcards)))))

;;; --------------------------------------------- Parameter ops -----------------------------------------------------

(defn- card-for-dashcard
  [state dashcard]
  (get (::cards state) (:card_id dashcard)))

(defn- check-card-resolved!
  "Throws `:unknown-card` when `dashcard` has a card that is not in the caller's `cards` map.
   That card is missing or unreadable, so an op that needs its metadata cannot run."
  [state dashcard]
  ;; Without this, a wire op would report a text-card or missing-column error for a card it simply cannot see.
  (when (and (:card_id dashcard) (nil? (card-for-dashcard state dashcard)))
    (fail! :unknown-card {:card-id (:card_id dashcard)})))

(defn- assoc-slug
  "Derive `:slug` from a parameter's name, as the editor's `setParameterName` does. Without it a
   parameter this tool creates is not addressable by slug — embedding, public links, and URL param
   sync all key on the slug — so a parameter that works in the editor would half-work here."
  [param]
  (cond-> param
    (:name param) (assoc :slug (u/slugify (:name param)))))

(defmethod apply-op "add_parameter"
  [state {:keys [parameter_id] :as op}]
  (when (find-row state :parameters parameter_id)
    (fail! :parameter-exists {:parameter-id parameter_id}))
  (insert-row state :parameters
              (-> (dissoc op :op :parameter_id)
                  (assoc :id parameter_id)
                  assoc-slug)))

(defn updated-parameter
  "The filter `parameter` as the `update_parameter` op `op` leaves it, with its slug unchanged."
  [parameter {:keys [clear] :as op}]
  ;; A parameter is a map, so clearing removes the key rather than setting it to nil — `merge` can only add, and a
  ;; stored explicit null is not the same as an absent property to the REST shape.
  (apply dissoc (merge parameter (dissoc op :op :parameter_id :clear)) (map keyword clear)))

(defmethod apply-op "update_parameter"
  [state {:keys [parameter_id clear] :as op}]
  (resolve-parameter! state parameter_id)
  (doseq [field (map keyword clear)
          :when (contains? op field)]
    (fail! :set-and-cleared {:field (name field)}))
  (update-row state :parameters parameter_id
              (fn [param]
                (cond-> (updated-parameter param op)
                  ;; only re-slug on a rename, so an unrelated edit can't rewrite the slug of a
                  ;; parameter created in the editor and break its existing URLs
                  (contains? op :name) assoc-slug))))

(defmethod apply-op "remove_parameter"
  [state {:keys [parameter_id]}]
  (resolve-parameter! state parameter_id)
  (-> state
      (remove-row :parameters parameter_id)
      (map-rows :parameters
                (fn [p]
                  (cond-> p
                    (contains? p :filteringParameters)
                    (update :filteringParameters (partial filterv #(not= parameter_id %))))))
      (map-rows :dashcards
                (fn [dc]
                  (-> dc
                      (drop-inline-parameter parameter_id)
                      (drop-mapping parameter_id))))))

(defmethod apply-op "move_parameter"
  [state {:keys [parameter_id index dashcard_id] :as op}]
  (resolve-parameter! state parameter_id)
  (when (and (contains? op :index) (contains? op :dashcard_id))
    (fail! :conflicting-parameter-destinations))
  (cond
    (contains? op :dashcard_id)
    (do (resolve-dashcard! state dashcard_id)
        (map-rows state :dashcards
                  (fn [dc]
                    (if (= dashcard_id (:id dc))
                      (add-inline-parameter dc parameter_id)
                      (drop-inline-parameter dc parameter_id)))))

    (contains? op :index)
    (or (move-row state :parameters parameter_id index)
        (fail! :parameter-index-out-of-range {:index index, :parameter-count (count (:parameters state))}))

    :else
    (fail! :missing-parameter-destination)))

(defn- wire-card!
  "The card behind the dashcard a wire op targets, or an error — a virtual dashcard (text, heading,
   link, iframe) has no query, so only a `[:text-tag …]` target (handled before this) can wire it."
  [state dashcard]
  (check-card-resolved! state dashcard)
  (or (card-for-dashcard state dashcard)
      (fail! :no-card-behind-dashcard {:dashcard-id (:id dashcard)})))

(defn- wire-one
  "Add or replace `parameter`'s mapping on `dashcard`. Returns the dashcard unchanged when its card
   exposes no target for `field-id`, unless `explicit?`, when that is an error."
  [state parameter dashcard field-id explicit?]
  (let [card   (if explicit? (wire-card! state dashcard) (card-for-dashcard state dashcard))
        target (when card (mapping-targets/target-for-field card parameter field-id))]
    (cond
      target
      (upsert-mapping dashcard (:id parameter) target)

      explicit?
      (fail! :field-not-exposed {:dashcard-id  (:id dashcard)
                                 :field-id     field-id
                                 :parameter-id (:id parameter)})

      :else dashcard)))

(defn- tag-target!
  "The mapping target for `target_tag` on `dashcard`'s card — `[:dimension [:template-tag …]]` for a
   field-filter or temporal-unit tag, `[:variable …]` for a raw variable, derived from the tag's actual
   type so the caller never has to know the distinction. A tag that doesn't exist on the card, or that
   can't back a parameter (snippet/card reference tags), is an error naming the tags that do."
  [state dashcard target-tag]
  (let [card      (wire-card! state dashcard)
        tag-types (mapping-targets/template-tag-types card)
        tag-type  (get tag-types target-tag)]
    (cond
      (nil? tag-type)
      (fail! :unknown-template-tag {:card-id (:card_id dashcard)
                                    :tag     target-tag
                                    :tags    (vec (sort (keys tag-types)))})

      :else
      (or (mapping-targets/target-for-tag target-tag tag-type)
          (fail! :unwireable-tag {:tag           target-tag
                                  :tag-type      (name tag-type)
                                  :wireable-tags (->> tag-types
                                                      (filter (fn [[nm t]] (mapping-targets/target-for-tag nm t)))
                                                      (map key)
                                                      sort
                                                      vec)})))))

(defn- text-tag-names
  "The `{{tag}}` placeholder names a dashcard's own content carries — a text or heading card's
   markdown, an iframe card's embed — which are what a `[:text-tag …]` target can bind. Empty for
   every other dashcard."
  [dashcard]
  (let [vs     (:visualization_settings dashcard)
        source (case (u/qualified-name (get-in vs [:virtual_card :display] ""))
                 ("text" "heading") (:text vs)
                 "iframe"           (:iframe vs)
                 nil)]
    (if (string? source)
      (into #{} (map :name) (lib/recognize-template-tags source))
      #{})))

(defn- check-text-tag-target!
  "A `[:text-tag <name>]` target binds a `{{name}}` placeholder in a virtual dashcard's own
   content, so it is validated against the dashcard, not a card — which text, heading, and iframe
   dashcards don't have."
  [dashcard [_ tag-name :as target]]
  (let [names (text-tag-names dashcard)]
    (when-not (contains? names tag-name)
      (fail! :unknown-text-tag {:target       target
                                :dashcard-id  (:id dashcard)
                                :placeholders (vec (sort names))}))))

(defn- checked-raw-target!
  "Coerce a raw `target` clause and verify it resolves to something the dashcard actually exposes
   for `parameter` — a wire whose target resolves to nothing saves cleanly and renders as
   \"unknown field\", which no error would ever catch. A `[:text-tag …]` target resolves against
   the dashcard's own content; everything else against its card."
  [state parameter dashcard target]
  (let [target (decoded-target target)]
    (if (= :text-tag (first target))
      (check-text-tag-target! dashcard target)
      (let [card (wire-card! state dashcard)]
        (when-not (mapping-targets/wireable-target? card parameter target)
          (fail! :unresolved-target {:target       target
                                     :card-id      (:card_id dashcard)
                                     :parameter-id (:id parameter)}))))
    target))

(defn- wire-target
  "Replace `parameter`'s mapping on the dashcard `dashcard-id` with `target`."
  [state dashcard-id parameter-id target]
  (update-row state :dashcards dashcard-id #(upsert-mapping % parameter-id target)))

(defmethod apply-op "wire_parameter"
  [state {:keys [parameter_id dashcard_id target_field target_tag target autowire]}]
  (let [parameter (resolve-parameter! state parameter_id)
        dashcard  (resolve-dashcard! state dashcard_id)]
    (cond
      target
      (wire-target state dashcard_id parameter_id
                   (checked-raw-target! state parameter dashcard target))

      target_tag
      (wire-target state dashcard_id parameter_id
                   (tag-target! state dashcard target_tag))

      target_field
      (let [state (update-row state :dashcards dashcard_id
                              #(wire-one state parameter % target_field true))]
        (if autowire
          (map-rows state :dashcards
                    #(if (= dashcard_id (:id %))
                       %
                       (wire-one state parameter % target_field false)))
          state))

      :else
      (fail! :missing-wire-target))))

(defmethod apply-op "unwire_parameter"
  [state {:keys [parameter_id dashcard_id] :as op}]
  (resolve-parameter! state parameter_id)
  (when (contains? op :dashcard_id)
    (resolve-dashcard! state dashcard_id))
  (map-rows state :dashcards
            (fn [dc]
              (if (or (not (contains? op :dashcard_id)) (= dashcard_id (:id dc)))
                (drop-mapping dc parameter_id)
                dc))))

;;; ------------------------------------------------ Entry ---------------------------------------------------------

(def ^:private parameter-ops
  "The ops that leave a parameter with the properties they send."
  #{"add_parameter" "update_parameter"})

(defn- placed-card-ids
  "The ids of the cards `op` puts on the dashboard."
  [op]
  (remove nil?
          (case (:op op)
            "add_card"     (cons (:card_id op) (:series op))
            "replace_card" [(:card_id op)]
            "set_series"   (:card_ids op)
            nil)))

(defn source-card-id
  "The card `parameter` takes its values from, or nil when its values come from somewhere else."
  [parameter]
  ;; Matches what the save read-checks: a source card counts only while the source type is card.
  (when (= :card (some-> (:values_source_type parameter) keyword))
    (get-in parameter [:values_source_config :card_id])))

(defn referenced-card-ids
  "The ids of the cards [[compile-ops]] may need a row for when applying `ops`, ops from [[prepare-ops]], to `dash`.
   Those are the cards on its dashcards and the cards the ops put on it.
   They also include the card in each config a parameter op sends or touches, since the op may make it the source.
   The caller resolves these into the `cards` map, leaving out the ones its user cannot read."
  [dash ops]
  (let [id->parameter (u/index-by :id (:parameters dash))
        op-card-ids   (fn [op]
                        (concat (placed-card-ids op)
                                (when (contains? parameter-ops (:op op))
                                  (for [p     [op (id->parameter (:parameter_id op))]
                                        :let  [card-id (get-in p [:values_source_config :card_id])]
                                        :when card-id]
                                    card-id))))]
    (-> (set (keep :card_id (:dashcards dash)))
        (into (mapcat op-card-ids) ops)
        (disj nil))))

(defn- dashboard-card-ids
  "The ids of every card `dash` references: on its dashcards, in their series, and as a parameter's card source.
   These are the references the save treats as already stored, and leaves alone."
  [dash]
  (-> #{}
      (into (mapcat (fn [dc] (cons (:card_id dc) (keep :id (:series dc))))) (:dashcards dash))
      (into (keep source-card-id) (:parameters dash))
      (disj nil)))

(defn- check-cards-resolved!
  "Every card `op` puts on the dashboard must be in the caller's `cards` map.
   So must the source card of a parameter it leaves with a card source, which may come from the config it already had.
   A card the dashboard already referenced before the ops is exempt, as the save leaves stored references alone.
   The caller leaves out the cards its user cannot read, so this is where an op naming one fails.
   `state` is the state after the op."
  [state op]
  (doseq [card-id (concat (placed-card-ids op)
                          (when (contains? parameter-ops (:op op))
                            (some-> (find-row state :parameters (:parameter_id op)) source-card-id vector)))
          :when   (not (contains? (::stored-card-ids state) card-id))
          :when   (not (contains? (::cards state) card-id))]
    (fail! :unknown-card {:card-id card-id})))

(defn- at-op
  "Calls `f`, adding `:op-index` and `:op-name` to any error from [[errors]] it throws about `op`, the op at `idx`."
  [idx op f]
  (try
    (f)
    (catch clojure.lang.ExceptionInfo e
      (throw (if-let [data (error-data e)]
               (ex-info (ex-message e) (assoc data :op-index idx :op-name (:op op)) e)
               e)))))

;; Strict tool-calling clients send every declared property, and fill the ones they do not set with null. The ops
;; that tell absent from null (`move` and `duplicate_card` on `tab`, `move_parameter` on `index` and `dashcard_id`,
;; `unwire_parameter` on `dashcard_id`) would otherwise read a filled-in null as a deliberate value.
(defn- compact-op
  "The op without its null-valued keys."
  [op]
  (u/remove-nils op))

(defn- prepared-op
  "The op at `idx`, checked against [[dashboard-op-schema/op-schema]] and then stripped of null values."
  [idx op]
  (at-op idx op #(if-let [explanation (mr/explain dashboard-op-schema/op-schema op)]
                   (fail! :invalid-op {:explanation (me/humanize explanation)})
                   ;; A patch's declared properties are nullable too, so a strict client fills them with null as well.
                   (cond-> (compact-op op)
                     (map? (:patch op)) (update :patch compact-op)))))

(defn prepare-ops
  "The ops, each checked against [[dashboard-op-schema/op-schema]] and then stripped of null values.
   A nil `ops` means none, and prepares to an empty vector.
   Throws `:invalid-op` when `ops` is not a sequence, or for the first op that breaks the schema.
   Run it before anything reads the ops, such as [[referenced-card-ids]].
   Ops it has already prepared come back as they are, so calling it again costs nothing."
  [ops]
  (cond
    (::prepared (meta ops))
    ops

    (or (nil? ops) (sequential? ops))
    (with-meta (into [] (map-indexed prepared-op) ops) {::prepared true})

    :else
    (fail! :invalid-op {:explanation ["ops must be a list"]})))

(defn- apply-op-at
  "Runs [[apply-op]] on `op`, the op at `idx`, then checks that the cards it references are resolved."
  [state idx op]
  ;; The card check runs second, so an op that is malformed in some other way reports that instead.
  (at-op idx op #(doto (apply-op state op)
                   (check-cards-resolved! op))))

(defn- series-ids
  "`dc` with its `:series` reduced to `{:id}` maps."
  [dc]
  ;; A hydrated dashcard carries full card rows in `:series`, and the save's dashcard schema allows only their ids.
  (cond-> dc
    (seq (:series dc)) (update :series (partial mapv #(select-keys % [:id])))))

(defn- slot
  "Where `card-id` shows on `dashcard`: `:card` for the dashcard's own card, the card's id for a series card, and nil
   when the dashcard doesn't show it."
  [{:keys [card_id series]} card-id]
  (cond
    (= card-id card_id)                :card
    (some #(= card-id (:id %)) series) card-id))

(defn- connections
  "The filter connections of `dashcards`, as a set of `[parameter-id dashcard-id card-id]`."
  [dashcards]
  (into #{}
        (for [{dashcard-id :id :keys [parameter_mappings]} dashcards
              {:keys [parameter_id card_id]}                parameter_mappings]
          [parameter_id dashcard-id card_id])))

(defn- slot-connections
  "The filter connections of `dashcards`, as a set of `[parameter-id dashcard-id slot]`, with the slot from [[slot]],
   or the card id for a card the dashcard doesn't show.
   The dashcard's own slot stays the same when `replace_card` changes its card."
  [dashcards]
  (into #{}
        (for [{dashcard-id :id :keys [parameter_mappings] :as dashcard} dashcards
              {:keys [parameter_id card_id]}                            parameter_mappings]
          [parameter_id dashcard-id (or (slot dashcard card_id) card_id)])))

(defn- asked-drops
  "The connections among `stored`, as [[slot-connections]] gives them, that `op` asks to drop.
   Those are a filter's for `remove_parameter` and `unwire_parameter`, on its one dashcard when the unwire names one,
   and a dashcard's for a `patch_dashcard` that sets its `parameter_mappings`."
  [stored {op-name :op, :keys [parameter_id dashcard_id patch], :as op}]
  ;; Judged by what the op names rather than what it removed, so asking to drop a connection an earlier op already
  ;; cleared still counts.
  (case op-name
    "remove_parameter" (filter (fn [[p]] (= parameter_id p)) stored)
    "unwire_parameter" (filter (fn [[p dc]]
                                 (and (= parameter_id p)
                                      (or (not (contains? op :dashcard_id)) (= dashcard_id dc))))
                               stored)
    "patch_dashcard"   (when (contains? patch :parameter_mappings)
                         (filter (fn [[_ dc]] (= dashcard_id dc)) stored))
    nil))

(defn- stored-slots
  "The stored slots the slot `s` stands for in `dashcard-origins`, one dashcard's origins from [[track-promotions]].
   A slot missing from them stands for itself."
  [dashcard-origins s]
  (get dashcard-origins s #{s}))

(defn- track-promotions
  "The origins after `op`, given the `origins` and `state` before it: for each dashcard id, a map from each current
   slot to the stored slots it stands for.
   Only a `replace_card` that promotes a series card changes them.
   A slot missing from them stands for itself."
  [origins state {:keys [op dashcard_id card_id]}]
  (let [promoted (when (= "replace_card" op)
                   (slot (find-row state :dashcards dashcard_id) card_id))]
    ;; A promoted series card's connection now shares the dashcard's own slot with the stored card's, but a drop
    ;; asked for before the promotion meant only one of them.
    (cond-> origins
      (int? promoted) (update dashcard_id
                              (fn [m]
                                (assoc m :card (set/union (stored-slots m :card) (stored-slots m promoted))))))))

(defn- stored-connections
  "The [[slot-connections]] of `dashcards`, with each slot replaced by the stored slots it stands for in `origins`."
  [origins dashcards]
  (into #{}
        (for [[parameter-id dashcard-id s] (slot-connections dashcards)
              stored-slot                  (stored-slots (get origins dashcard-id) s)]
          [parameter-id dashcard-id stored-slot])))

(defn- apply-op-tracking-drops
  "Runs [[apply-op-at]] on `op`, the op at `idx`, and updates two keys of `state`.
   It keeps the origins [[track-promotions]] gives under `::slot-origins`.
   It keeps under `::asked-drops` the stored connections an op asked to drop, as [[asked-drops]] finds them, less those
   a later op restored.
   It reads the stored connections from `::stored-connections`."
  [state idx op]
  (let [origins (track-promotions (::slot-origins state) state op)
        state'  (assoc (apply-op-at state idx op) ::slot-origins origins)
        asked   (into (::asked-drops state) (asked-drops (::stored-connections state) op))]
    (assoc state' ::asked-drops (set/difference asked (stored-connections origins (:dashcards state'))))))

(defn- current-slot
  "Where the stored slot `stored-slot` of `dashcard` is after the ops, given the dashcard's `origins` from
   [[track-promotions]]: the dashcard's own slot for its stored card or a promoted series card, the series card's id
   while it is still one, and nil once it is gone."
  [dashcard origins stored-slot]
  (cond
    (contains? (stored-slots origins :card) stored-slot) :card
    (= stored-slot (slot dashcard stored-slot))          stored-slot))

(defn- dropped-connections
  "The filter connections of `current` that `payload` lost, as `{:parameter_id :dashcard_id :card_id :series}` maps.
   The `:card_id` is the card that is no longer filtered, and `:series` is true when that is a series card.
   A connection counts only when its filter and its dashcard survive, its card is still on the dashcard or was
   replaced, and the ops didn't drop it on purpose.
   The `state` is the folded compiler state, read for `::slot-origins` and `::asked-drops`, both keyed by stored slot."
  [current payload {::keys [slot-origins asked-drops]}]
  (let [surviving-parameter? (into #{} (map :id) (:parameters payload))
        stored-dashcards     (u/index-by :id (:dashcards current))
        saved-dashcards      (u/index-by :id (:dashcards payload))
        kept                 (stored-connections slot-origins (:dashcards payload))]
    (->> (for [[parameter-id dashcard-id card-id] (connections (:dashcards current))
               :when (surviving-parameter? parameter-id)
               :let  [dashcard    (saved-dashcards dashcard-id)
                      ;; A stored mapping onto a card the dashcard doesn't show filtered nothing, so it has no slot.
                      stored-slot (slot (stored-dashcards dashcard-id) card-id)
                      connection  [parameter-id dashcard-id stored-slot]
                      new-slot    (when (and dashcard stored-slot)
                                    (current-slot dashcard (get slot-origins dashcard-id) stored-slot))]
               :when (and new-slot
                          (not (contains? kept connection))
                          (not (contains? asked-drops connection)))]
           ;; A stored card and the series card promoted over it share a slot, so they can report the same row.
           {:parameter_id parameter-id
            :dashcard_id  dashcard-id
            :card_id      (if (= :card new-slot) (:card_id dashcard) new-slot)
            :series       (not= :card new-slot)})
         set
         (sort-by (juxt :parameter_id :dashcard_id :card_id))
         vec)))

(defn compile-ops
  "Fold `ops` over `current`, a dashboard hydrated with `[:dashcards :series :card] :tabs`.
   Returns `{:dashcards :tabs :parameters}`, the full-replacement payload `update-dashboard!` saves.
   Each dashcard's `:series` holds only card ids.
   New rows carry the caller's negative ids.
   It runs the ops through [[prepare-ops]] before applying any, so it also takes ops that have not been through it.
   The `cards` map holds the row of each card the ops may touch, keyed by id.
   It covers the cards [[referenced-card-ids]] finds, leaving out the ones the user cannot read.
   A card the dashboard already references needs no row, as the save leaves stored references alone.
   This namespace does no I/O, so the caller resolves them.
   A card that an op gives a position stays where the op put it.
   A resized card keeps its place unless a card given a position, or a resized card before it, covers it.
   Resized cards count in reading order, so the one before it sits above it or to its left.
   Either pushes down the cards it covers, and a card that no op placed moves only then.
   The ops' other effects ride in the payload's metadata, read by [[effects]].
   Throws an error from [[errors]] on the first invalid op; read it with [[error-data]]."
  [current ops cards]
  (let [ops     (prepare-ops ops)
        state   (-> (reduce-kv apply-op-tracking-drops
                               (assoc (init-state current cards)
                                      ::stored-card-ids    (dashboard-card-ids current)
                                      ::stored-connections (slot-connections (:dashcards current))
                                      ::asked-drops        #{})
                               ops)
                    check-tab-coverage!
                    settle-layout)
        payload (-> state
                    (select-keys [:dashcards :tabs :parameters])
                    (update :dashcards (partial mapv series-ids)))]
    (with-meta payload
               {::effects {:pushed-dashcard-ids (::pushed state)
                           :dropped-connections (dropped-connections current payload state)}})))

(defn effects
  "What the ops did beyond the payload [[compile-ops]] returns, read from its metadata.
   Its `:pushed-dashcard-ids` are the ids of the stored dashcards pushed down for cards the ops placed, in save order.
   Its `:dropped-connections` are the filter connections the ops dropped without asking, as
   `{:parameter_id :dashcard_id :card_id :series}` maps, with `:series` true for a series card's connection."
  [payload]
  (::effects (meta payload)))
