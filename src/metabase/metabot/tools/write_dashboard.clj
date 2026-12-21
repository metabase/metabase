(ns metabase.metabot.tools.write-dashboard
  "The `write_dashboard` tool: create, edit, trash and restore dashboards.

  One call is one save.
  It takes MCP's dashboard ops, without `add_iframe`, `add_action` and `patch_dashcard`.
  It saves them through the shared writer in [[metabase.metabot.toolkit.dashboard-write]], which MCP's
  `dashboard_write` uses too, so both tools get the same permission checks, transactions and events.

  The model sees the ops as one flat object with the fields of all ops. Malli still checks each op with its own closed
  map, after the null fields of the op are removed.

  The `add_card` and `replace_card` ops also take a `chart_id` from the conversation.
  The tool saves each such chart as a question of the target dashboard, in the same transaction as the ops, so a
  failed call saves nothing.
  A chart saved to that dashboard earlier in the conversation is reused, so a retry doesn't duplicate questions.

  A successful call returns the saved dashboard to the model and sends the frontend a `dashboard_saved` data part."
  (:require
   [clojure.string :as str]
   [flatland.ordered.map :refer [ordered-map]]
   [malli.core :as mc]
   [malli.json-schema :as mjs]
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.appearance.core :as appearance]
   [metabase.lib-be.core :as lib-be]
   [metabase.metabot.agent.streaming :as streaming]
   [metabase.metabot.curation :as curation]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.tmpl :as te]
   [metabase.metabot.toolkit.dashboard-op-schema :as dashboard-op-schema]
   [metabase.metabot.toolkit.dashboard-ops :as dashboard-ops]
   [metabase.metabot.toolkit.dashboard-write :as dashboard-write]
   [metabase.metabot.tools.core :as tools]
   [metabase.metabot.tools.entity-details :as entity-details]
   [metabase.metabot.tools.recoverable.common :as recoverable.common]
   [metabase.metabot.tools.save-entity :as save-entity]
   [metabase.metabot.tools.shared :as shared]
   [metabase.metabot.tools.shared.llm-shape :as llm-shape]
   [metabase.models.interface :as mi]
   [metabase.queries.models.card :as queries.card]
   [metabase.util :as u]
   [metabase.util.malli.json-schema :as mu.json-schema]
   [metabase.util.quoting :as quoting]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------- Arguments ----------------------------------------------------

(def ^:private excluded-ops
  "MCP ops this tool leaves out. They edit things nothing asks Metabot for, such as raw visualization settings."
  #{"add_action"
    "add_iframe"
    "patch_dashcard"})

(def ^:private chart-ops
  "The ops that take a chart from the conversation in place of a `card_id`."
  #{"add_card" "replace_card"})

(def ^:private chart-source-entries
  "The entries that replace `card_id` in [[chart-ops]]."
  [[:card_id {:optional true} [:maybe :int]]
   [:chart_id {:optional true} [:maybe save-entity/chart-id-schema]]
   [:name {:optional true} [:maybe (save-entity/name-schema nil)]]])

(defn- with-chart-source
  "An op entry of [[dashboard-op-schema/op-schema]], with its `card_id` replaced by [[chart-source-entries]]."
  [[op-name [tag props & entries]]]
  [op-name (into [tag props]
                 (mapcat #(if (= :card_id (first %)) chart-source-entries [%]))
                 entries)])

(defn- with-field-list-error
  "An op entry whose closed map, given a field it does not take, names its own fields in the error.
  Any other error keeps Malli's text, because the `:error/fn` returns nil for it."
  [[op-name [tag props & entries]]]
  (let [fields  (map #(str "`" (name (first %)) "`") entries)
        message (str "is not taken by `" op-name "`, which takes only "
                     (str/join ", " (butlast fields)) " and " (last fields))]
    [op-name (into [tag (assoc props :error/fn (fn [{error-type :type} _]
                                                 (when (= ::mc/extra-key error-type)
                                                   message)))]
                   entries)]))

(defn- without-null-fields
  "`op` without its null fields, or any other value unchanged.
  A null means \"left out\" in an op, and a model can send null for every field of the flat op object."
  [op]
  (cond-> op
    (map? op) u/remove-nils))

;;; The model sees one flat object for an op, with the fields of all ops, not one closed object for each op. The
;;; closed Malli maps of [[op-schema]] still check each op.

(def ^:private field-descriptions
  "The only description the model sees for a field of the flat op object.

  Each field has one text for all ops, and a field with no entry has none."
  {:id                   "Negative id you choose for a new card or tab (-1, -2, …); later ops can use it."
   :dashcard_id          "Real id, or a negative id from this call."
   :card_id              "Id of a saved question, model or metric."
   :chart_id             "Id of a chart from this conversation. It is saved as a question on this dashboard."
   :name                 "Name of the question saved from `chart_id`, or label of the tab or filter."
   :tab                  "Tab id, or a negative id from this call. Omit it when the dashboard has no tabs."
   :position             "Zero-based slot on the 24-column grid. Omit it to use the first free slot."
   :size                 "In grid cells. Required by `resize`; elsewhere omit it for the default size."
   :series               "Ids of cards to overlay."
   :inline_parameters    "Parameter ids to show on this card, not in the header."
   :text                 "Plain text."
   :index                "Zero-based place, counting the other tabs or parameters only."
   :parameter_id         "Short string you choose and reuse."
   :target_field         "Field id to filter on; the usual choice."
   :target_tag           "Template tag name of a SQL question."
   :target               (str "Raw mapping target, only when `target_field` and `target_tag` cannot say it, e.g. "
                              "[\"text-tag\",\"name\"] for {{name}} in a text card.")
   :autowire             "With `target_field`: also connect every other card that has the field."
   :type                 (str "Parameter type, e.g. \"string/=\", \"string/contains\", \"number/=\", "
                              "\"number/between\", \"date/all-options\", \"date/relative\", \"id\", \"temporal-unit\".")
   :sectionId            "\"string\", \"number\", \"date\" or \"id\"."
   :default              "A scalar, or an array for multi-select."
   :required             "The dashboard needs a value; pair it with a default."
   :temporal_units       "Allowed units of a \"temporal-unit\" parameter."
   :values_query_type    "Dropdown list, search box or free text."
   :values_source_type   "Omit it to use the values of the connected field."
   :values_source_config "{\"values\": [...]} for static-list, {\"card_id\": n, \"value_field\": target} for card."
   :filteringParameters  "Ids of parameters whose values narrow this one."
   :clear                "Settings to remove."})

(def ^:private parameter-settings
  "The optional settings of `add_parameter` and `update_parameter`, as their op lines name them."
  (str "type?, sectionId?, default?, required?, isMultiSelect?, temporal_units?, values_query_type?, "
       "values_source_type?, values_source_config?, filteringParameters?"))

(def ^:private op-lines
  "The line of each op in the description of `ops`: its fields, with `?` after an optional one, and then a note after
  the first period. The field list must name exactly the fields of the op; a test checks it against [[op-schema]]."
  {"add_card"         "id, card_id or (chart_id and name), tab?, position?, size?, series?, inline_parameters?"
   "add_text"         "id, markdown, tab?, position?, size?, inline_parameters?"
   "add_heading"      "id, text, tab?, position?, size?, inline_parameters?"
   "add_link"         "id, url or entity, tab?, position?, size?, inline_parameters?"
   "duplicate_card"   "id, dashcard_id, tab?, position?"
   "replace_card"     (str "dashcard_id, card_id or (chart_id and name). Keeps slot and size; resets series, filter "
                           "connections and visualization settings.")
   "move"             "dashcard_id, tab?, position?"
   "resize"           "dashcard_id, size"
   "remove"           "dashcard_id"
   "set_series"       "dashcard_id, card_ids. Replaces the overlaid series; [] clears them."
   "add_tab"          (str "id, name. Existing cards go to it only when it is the only tab; otherwise `move` them in "
                           "the same call.")
   "rename_tab"       "tab_id, name"
   "move_tab"         "tab_id, index"
   "duplicate_tab"    "id, tab_id"
   "remove_tab"       "tab_id. Also deletes its cards."
   "add_parameter"    (str "parameter_id, name, " parameter-settings ". Filters nothing until wire_parameter.")
   "update_parameter" (str "parameter_id, name?, clear?, " parameter-settings ". Only what you pass changes; null "
                           "changes nothing, so name a setting in `clear` to remove it.")
   "remove_parameter" "parameter_id. Archives the subscriptions that set a value for it."
   "move_parameter"   "parameter_id, index or dashcard_id. With `dashcard_id`, shows it on that card."
   "wire_parameter"   "parameter_id, dashcard_id, target_field or target_tag or target, autowire?"
   "unwire_parameter" "parameter_id, dashcard_id?. Omit `dashcard_id` to disconnect every card."})

(defn- field-json-schema
  "The JSON Schema of the op field `schema`, with `[:maybe X]` unwrapped and every description removed, its own too."
  [schema]
  (->> (mjs/transform (cond-> schema
                        (= :maybe (mc/type schema)) (-> mc/children first)))
       (mu.json-schema/postwalk-schemas #(dissoc % :description))))

(defn- merged-field-json-schema
  "One JSON Schema for the `field` that several ops give the JSON Schemas `json-schemas`. It keeps the keywords they
  all agree on, so a bound that only some ops set is not published. Throws when they disagree on `type` or `enum`."
  [field json-schemas]
  (let [[json-schema :as variants] (distinct json-schemas)]
    (when (next (distinct (map (juxt :type :enum) variants)))
      (throw (ex-info (str "The ops give the field " field " different types or enums.")
                      {:field field, :json-schemas variants})))
    (into {}
          (filter (fn [[k v]] (every? #(= v (get % k)) variants)))
          json-schema)))

(defn- nullable
  "`json-schema` that also accepts null, as a published `[:maybe X]` does."
  [json-schema]
  ;; a schema that accepts anything accepts null already, and the shared helper would wrap it in an `anyOf`
  (cond-> json-schema
    (not-every? mu.json-schema/annotation-keys (keys json-schema)) mu.json-schema/nullable))

(defn- flat-op-json-schema
  "The JSON Schema the model sees for one op of the `:multi` `op-schema`: one object with the fields of all ops, and
  `op` as the only required field. The properties keep the order of the op schemas, with `op` first."
  [[_tag _props & children]]
  (let [field-schemas (reduce (fn [acc [field _props schema]]
                                (update acc field (fnil conj []) (field-json-schema schema)))
                              (ordered-map)
                              (for [[_op-name op-map] children
                                    entry             (mc/children (mc/schema op-map))
                                    :when             (not= :op (first entry))]
                                entry))]
    {:type       "object"
     :required   ["op"]
     :properties (into (ordered-map :op {:type "string", :enum (mapv first children)})
                       (for [[field json-schemas] field-schemas]
                         [field (cond-> (nullable (merged-field-json-schema field json-schemas))
                                  (field-descriptions field) (assoc :description (field-descriptions field)))]))}))

(def ^:private op-schema
  "One op: [[dashboard-op-schema/op-schema]] without [[excluded-ops]], with [[chart-ops]] taking a `chart_id`.
  Its null fields are removed before the check, and the model sees it as [[flat-op-json-schema]]."
  (let [[tag props & children] dashboard-op-schema/op-schema
        children               (into []
                                     (comp (remove (comp excluded-ops first))
                                           (map #(cond-> % (chart-ops (first %)) with-chart-source))
                                           (map with-field-list-error))
                                     children)
        schema                 (into [tag (assoc props
                                                 :error/message (str "should be one of: "
                                                                     (str/join ", " (map first children)))
                                                 :decode/llm-null-fields without-null-fields)]
                                     children)]
    (assoc-in schema [1 :json-schema] (flat-op-json-schema schema))))

(def ^:private ops-description
  "The description of the `ops` argument: one line for each op, from [[op-lines]]."
  (str/join "\n" (cons (str "Edits applied in order and saved together. Each op takes only the fields listed here"
                            " (? = optional; `a or b` = exactly one of them):")
                       (for [[op-name] (drop 2 op-schema)]
                         (str "- " op-name ": " (op-lines op-name))))))

;; A null means "left out" for every argument, because strict providers fill every unset optional field with null.
(def ^:private args-schema
  [:map {:closed true}
   [:dashboard_id {:optional true}
    [:maybe [:int {:min         1
                   :description "Id of the dashboard to change. Omit it to create a dashboard."}]]]
   [:name {:optional true}
    [:maybe (save-entity/name-schema (str "Dashboard name. Required to create one: the user's name for it, or one you"
                                          " choose."))]]
   [:description {:optional true}
    [:maybe [:string {:description "Plain-text description of what the dashboard shows."}]]]
   [:collection_id {:optional true}
    [:maybe [:or {:description (str "Collection id to save the dashboard in or move it to, or \"root\" for the "
                                    "top-level collection. A new dashboard goes to the user's personal "
                                    "collection when this is omitted.")}
             [:int {:min 1}]
             [:= "root"]]]]
   [:archived {:optional true}
    [:maybe [:boolean {:description (str "Existing dashboards only: true moves the dashboard to the trash, false "
                                         "restores it. Don't send ops with it.")}]]]
   [:clear {:optional true}
    [:maybe [:sequential [:enum {:description "Existing dashboards only: attributes to remove."} "description"]]]]
   [:ops {:optional true}
    [:maybe [:sequential {:description ops-description} op-schema]]]])

(def ^:private plain-attribute-keys
  "The dashboard attributes the writer takes as the model sends them. The `collection_id` and `clear` are resolved."
  [:name :description :archived])

;;; --------------------------------------------------- Errors -----------------------------------------------------

(tools/defrecoverable invalid-request!
  "The arguments are well formed but don't make sense together."
  {:payload [:map {:closed true}
             [:problem [:enum :name-required :archived-on-create :clear-on-create :archived-with-ops
                        :description-set-and-cleared :no-changes]]]}
  [{:keys [problem]}]
  {:message  (case problem
               :name-required               (str "A new dashboard needs a `name`. Use the user's name for it, or"
                                                 " choose a short one that says what it shows.")
               :archived-on-create          (str "`archived` applies only to an existing dashboard. Pass"
                                                 " `dashboard_id` to trash or restore one.")
               :clear-on-create             "`clear` applies only to an existing dashboard."
               :archived-with-ops           (str "`archived` can't be sent with `ops`. Trash or restore the dashboard"
                                                 " in one call, and edit it in another.")
               :description-set-and-cleared "`description` is both set and cleared. Pass one or the other."
               :no-changes                  "This call changes nothing. Pass the attributes or `ops` to change.")
   :recovery []})

(tools/defrecoverable dashboard-not-writable!
  "The user can read the dashboard but cannot edit it."
  {:payload     [:map {:closed true} [:dashboard-id :int]]
   :status-code 403}
  [{:keys [dashboard-id]}]
  {:message  (str "You can view dashboard " dashboard-id " but can't edit it, so nothing was saved.")
   :recovery [{:uses #{}
               :text "Tell the user why."}
              {:uses #{"write_dashboard"}
               :text (str "If they want, use `write_dashboard` to create a dashboard in their personal collection"
                          " instead.")}]})

(tools/defrecoverable collection-trashed!
  "The collection the dashboard would be created in or moved to is in the trash."
  {:payload     [:map {:closed true} [:collection-id :int]]
   :status-code 404}
  [{:keys [collection-id]}]
  {:message  (str "Collection " collection-id " is in the trash, so the dashboard can't be saved there. Nothing was"
                  " saved.")
   :recovery [{:uses #{"read_resource"}
               :text (str "To use another collection, read `metabase://collections?tree=true` with `read_resource`"
                          " and pass the id of one with `can_write=true` as `collection_id`.")}
              {:uses #{}
               :text (str "Or ask the user whether to restore the collection from the trash first, or which"
                          " collection to use.")}]})

(tools/defrecoverable collection-not-writable!
  "The user can see the collection the dashboard would be created in or moved to, but can't save to it.
  The `:collection-id` is absent for the root collection. `:creating?` is true on a create."
  {:payload     [:map {:closed true}
                 [:collection-id {:optional true} :int]
                 [:creating?     :boolean]]
   :status-code 403}
  [{:keys [collection-id creating?]}]
  {:message  (str "The user can't save dashboards to "
                  (if collection-id (str "collection " collection-id) "the root collection")
                  ". Nothing was saved.")
   :recovery (into [{:uses #{"read_resource"}
                     :text (str "To use another collection, read `metabase://collections?tree=true` with"
                                " `read_resource` and pass the id of one with `can_write=true` as `collection_id`.")}]
                   (if creating?
                     [{:uses #{}
                       :text (str "Or omit `collection_id` to create the dashboard in the user's personal"
                                  " collection, or ask the user which collection to use.")}]
                     [{:uses #{}
                       :text "Or ask the user which collection to move it to."}]))})

(tools/defrecoverable dashboard-not-restorable!
  "The dashboard can't be restored to the collection it was trashed from: it went to the trash with that collection,
  or that collection is gone, trashed, or not writable."
  {:payload [:map {:closed true} [:dashboard-id :int]]}
  [{:keys [dashboard-id]}]
  {:message  (str "Dashboard " dashboard-id " can't be restored to its old collection, because that collection is in"
                  " the trash or the user can't save to it. Nothing was saved.")
   :recovery [{:uses #{"write_dashboard"}
               :text (str "To restore it into another collection, call `write_dashboard` with `archived: false` and"
                          " that collection's `collection_id`.")}
              {:uses #{}
               :text (str "Or ask the user whether to restore its collection from the trash first, or which"
                          " collection to restore the dashboard to.")}]})

(defn- ids-text
  "The ids in `ids`, joined for a sentence."
  [ids]
  (str/join ", " ids))

(tools/defrecoverable cards-not-curated!
  "This Metabot only uses curated content, and the ops use questions that aren't curated.
  They add or place those questions, or make a filter take its values from one.
  The `:card-ids` are those questions, each one the user can read."
  {:payload [:map {:closed true} [:card-ids [:sequential {:min 1} :int]]]}
  [{:keys [card-ids]}]
  {:message  (str (if (next card-ids) "Questions " "Question ") (ids-text card-ids)
                  " can't be added or give a filter its values: this Metabot only uses curated content."
                  " Nothing was saved.")
   :recovery [{:uses #{"search"}
               :text "Call `search` to find curated questions, models, or metrics and add one of those instead."}]})

(tools/defrecoverable cards-in-other-dashboards!
  "The ops place questions saved inside other dashboards, which only those dashboards can show.
  Each of `:cards` is a question the user can read, with the dashboard it is saved in."
  {:payload [:map {:closed true}
             [:cards [:sequential {:min 1} [:map {:closed true}
                                            [:card-id      :int]
                                            [:dashboard-id :int]]]]]}
  [{:keys [cards]}]
  {:message  (str "A question saved in a dashboard can be shown only on that dashboard, and these are saved in other"
                  " dashboards: "
                  (str/join ", " (for [{:keys [card-id dashboard-id]} cards]
                                   (str "question " card-id " (dashboard " dashboard-id ")")))
                  ". Nothing was saved.")
   :recovery [{:uses #{"construct_notebook_query" "create_chart"}
               :text (str "To show the same data, build a query on the question with `construct_notebook_query`,"
                          " chart it with `create_chart`, and add that chart with `chart_id` and a `name`. It is"
                          " saved as a new question on this dashboard.")}
              {:uses #{}
               :text "Or ask the user which question to add instead."}]})

(defn- quoted-list
  "The strings in `values`, quoted and joined for a sentence."
  [values]
  (str/join ", " (map quoting/quoted values)))

(def ^:private op-error-details
  "For each op error code, a function from the error data to the sentence explaining it.
  Values the model sent are quoted."
  {:invalid-op
   (fn [{:keys [explanation]}]
     (str "The op is malformed: " (quoting/quoted (pr-str explanation)) "."))

   :invalid-payload
   (fn [{:keys [explanation]}]
     (str "The change would make an invalid dashboard: " (quoting/quoted (pr-str explanation)) "."))

   :duplicate-new-id
   (fn [{:keys [id]}]
     (str "Id " id " is already used in this call. Give each new card or tab its own negative id."))

   :unknown-dashcard
   (fn [{:keys [dashcard-id]}]
     (str "The dashboard has no card with dashcard id " dashcard-id "."))

   :unknown-card
   (fn [{:keys [card-id]}]
     (str "There's no question with id " (quoting/quoted card-id) " that the user can read."))

   :unknown-tab
   (fn [{:keys [tab-id]}]
     (str "The dashboard has no tab with id " tab-id "."))

   :no-free-space
   (fn [_]
     "The tab has no free space for another card. Pass a `position`, or remove or resize a card first.")

   :link-needs-url-or-entity
   (fn [_] "Pass exactly one of `url` or `entity`.")

   :unpatchable-key
   (fn [{:keys [key use-op]}]
     (str (quoting/quoted key) " can't be patched. Use the " (quoting/quoted use-op) " op."))

   :unknown-patch-key
   (fn [{:keys [key]}]
     (str (quoting/quoted key) " is not a dashcard property that can be patched."))

   :tab-index-out-of-range
   (fn [{:keys [index tab-count]}]
     (str "Index " index " is out of range. The dashboard has " tab-count " tabs."))

   :cards-without-tab
   (fn [{:keys [dashcard-ids]}]
     ;; New rows carry the caller's negative ids. A stored card with no tab predates the dashboard's tabs, and the
     ;; result lists it as `all_tabs`, so the model needs to hear that saving any ops makes it pick a tab for it.
     (let [{added true, stored false} (group-by neg? dashcard-ids)]
       (str/join " "
                 (cond-> ["The dashboard has tabs, so every card needs one."]
                   (seq added)
                   (conj (str "Cards " (ids-text added) " have none. Pass `tab` on the op that adds a card,"
                              " or `move` it to a tab."))
                   (seq stored)
                   (conj (str "Cards " (ids-text stored) " were already on the dashboard with no tab, so they show"
                              " on every tab. The save needs each of them on one tab: `move` them to a tab in this"
                              " call."))))))

   :overlapping-cards
   (fn [{:keys [dashcard-ids]}]
     (str "Cards " (ids-text dashcard-ids) " would overlap, and this call gives both a `position`."
          " Give them positions that don't cover each other. Other cards move down by themselves."))

   :past-grid-edge
   (fn [{:keys [dashcard-id col size-x]}]
     (str "Card " dashcard-id " would run past the grid's right edge: `col` " col " plus `size_x` " size-x
          " is more than 24. Move it left or make it narrower."))

   :unknown-parameter
   (fn [{:keys [parameter-id]}]
     (str "The dashboard has no filter with id " (quoting/quoted parameter-id) "."))

   :parameter-exists
   (fn [{:keys [parameter-id]}]
     (str "Filter " (quoting/quoted parameter-id) " already exists. Use `update_parameter` to change it."))

   :set-and-cleared
   (fn [{:keys [field]}]
     (str (quoting/quoted field) " is both set and cleared. Pass one or the other."))

   :conflicting-parameter-destinations
   (fn [_] "Pass exactly one of `index` or `dashcard_id`.")

   :missing-parameter-destination
   (fn [_] "Pass `index` to reorder the filters, or `dashcard_id` to show the filter on a card.")

   :parameter-index-out-of-range
   (fn [{:keys [index parameter-count]}]
     (str "Index " index " is out of range. The dashboard has " parameter-count " filters."))

   :field-not-exposed
   (fn [{:keys [dashcard-id field-id parameter-id]}]
     (str "Dashcard " dashcard-id " has no column for field " field-id ", so filter " (quoting/quoted parameter-id)
          " can't be connected to it. Connect it only to cards whose question uses that field."))

   :no-card-behind-dashcard
   (fn [{:keys [dashcard-id]}]
     (str "Dashcard " dashcard-id " has no question. A text or heading card takes only a `target` of"
          " [\"text-tag\", \"<name>\"] for a {{name}} placeholder in its text."))

   :mapping-card-not-on-dashcard
   (fn [{:keys [dashcard-id card-id]}]
     (str "Question " card-id " is not on dashcard " dashcard-id "."))

   :unknown-template-tag
   (fn [{:keys [card-id tag tags]}]
     (str "Question " card-id " has no variable named " (quoting/quoted tag) ". "
          (if (seq tags)
            (str "Its variables are " (quoted-list tags) ".")
            "It has none, so connect the filter with `target_field`.")))

   :unwireable-tag
   (fn [{:keys [tag tag-type wireable-tags]}]
     (str "Variable " (quoting/quoted tag) " has type " (quoting/quoted tag-type) " and can't take a filter value. "
          (if (seq wireable-tags)
            (str "Variables that can: " (quoted-list wireable-tags) ".")
            "The question has no variables that can.")))

   :unknown-text-tag
   (fn [{:keys [dashcard-id placeholders]}]
     (str "The target matches no {{placeholder}} in the text of dashcard " dashcard-id ". "
          (if (seq placeholders)
            (str "Its placeholders are " (quoted-list placeholders) ".")
            "It has none.")))

   :unresolved-target
   (fn [{:keys [card-id parameter-id]}]
     (str "Filter " (quoting/quoted parameter-id) " can't be connected to question " card-id
          ", which has no matching column or variable."))

   :missing-wire-target
   (fn [_] "Pass one of `target_field`, `target_tag` or `target`.")

   ::card-and-chart
   (fn [_] "Pass one of `card_id` or `chart_id`, not both.")

   ::no-card-source
   (fn [_] "Pass `card_id` for a saved question, or `chart_id` for a chart from this conversation.")

   ::chart-without-name
   (fn [_] "Pass `name`, the name of the question the chart becomes.")})

(tools/defrecoverable dashboard-op-rejected!
  "An op is invalid, so nothing was saved.
  The `:dashboard-id` is the dashboard being edited, and is absent on a create."
  {:payload [:map {:closed true}
             [:code         (into [:enum] (keys op-error-details))]
             [:data         :map]
             [:dashboard-id {:optional true} :int]
             [:op-index     {:optional true} :int]
             [:op-name      {:optional true} [:maybe :string]]]}
  [{:keys [code data dashboard-id op-index op-name]}]
  (let [detail ((get op-error-details code) data)]
    {:message  (str (when op-index
                      (str "ops[" op-index "]" (when op-name (str " (" op-name ")")) ": "))
                    detail " Nothing was saved.")
     :recovery (if dashboard-id
                 [{:uses #{"read_resource"}
                   :text (str "To check the ids of its cards, read `metabase://dashboard/" dashboard-id "/items`"
                              " with `read_resource`.")}]
                 [])}))

(defn- op-rejected!
  "Throws [[dashboard-op-rejected!]] for the compiler error `data`, as [[dashboard-ops/error-data]] reads it.
  The `dashboard-id` is the dashboard being edited, or nil on a create."
  [dashboard-id {code ::dashboard-ops/error :keys [op-index op-name] :as data}]
  (dashboard-op-rejected!
   (cond-> {:code code
            :data (dissoc data ::dashboard-ops/error :op-index :op-name)}
     dashboard-id (assoc :dashboard-id dashboard-id)
     op-index     (assoc :op-index op-index)
     op-name      (assoc :op-name op-name))))

(defn- do-with-op-errors
  "Calls `thunk`, converting a compiler error from [[dashboard-ops/errors]] into [[dashboard-op-rejected!]].
  The `dashboard-id` is the dashboard being edited, or nil on a create."
  [dashboard-id thunk]
  (try
    (thunk)
    (catch clojure.lang.ExceptionInfo e
      (if-let [data (dashboard-ops/error-data e)]
        (op-rejected! dashboard-id data)
        (throw e)))))

;;; -------------------------------------------------- Checks ------------------------------------------------------

(defn- check-not-trashed!
  "Throws when `dashboard` is in the trash and `changes`, the arguments or attributes saved to it, don't restore it.
  A restore that keeps the dashboard's collection must pass the trash's own check, `can_restore`, so the dashboard
  doesn't stay in a trashed collection. A restore that also moves it is checked as a move."
  [dashboard {:keys [archived] :as changes}]
  (when (:archived dashboard)
    (cond
      (not (false? archived))
      (save-entity/destination-archived! {:kind :dashboard, :id (:id dashboard)})

      (and (not (contains? changes :collection_id))
           (not (:can_restore (t2/hydrate dashboard :can_restore))))
      (dashboard-not-restorable! {:dashboard-id (:id dashboard)}))))

(defn- target-dashboard
  "The dashboard `args` edit, unhydrated, or nil on a create. [[save!]] rereads it to compile against.
  Throws unless the user can edit it, and when it is in the trash and `args` don't restore it."
  [{:keys [dashboard_id] :as args}]
  (when dashboard_id
    (let [dashboard (tools/with-entity {:kind :dashboard, :id dashboard_id}
                      (api/read-check :model/Dashboard dashboard_id))]
      (when-not (mi/can-write? (t2/hydrate dashboard :can_write))
        (dashboard-not-writable! {:dashboard-id dashboard_id}))
      (check-not-trashed! dashboard args)
      dashboard)))

(defn- check-collection-writable!
  "Throws unless the user can save a dashboard to the collection with `collection-id`, nil for the root collection.
  A collection in the trash is refused. `creating?` says whether the dashboard is new, which changes the advice."
  [collection-id creating?]
  (when collection-id
    (let [collection (tools/with-entity {:kind :collection, :id collection-id}
                       (api/read-check :model/Collection collection-id))]
      (when (:archived collection)
        (collection-trashed! {:collection-id collection-id}))))
  (try
    (api/create-check :model/Dashboard {:collection_id collection-id})
    (catch clojure.lang.ExceptionInfo e
      (if (= 403 (:status-code (ex-data e)))
        (collection-not-writable! (cond-> {:creating? creating?} collection-id (assoc :collection-id collection-id)))
        (throw e)))))

(defn- check-request!
  "Throws [[invalid-request!]] when the arguments don't make sense together."
  [{:keys [dashboard_id ops clear] :as args}]
  (let [creating? (nil? dashboard_id)
        problem   (cond
                    (and creating? (not (contains? args :name))) :name-required
                    (and creating? (contains? args :archived))   :archived-on-create
                    (and creating? (seq clear))                  :clear-on-create
                    (and (contains? args :archived) (seq ops))   :archived-with-ops
                    (and (contains? args :description)
                         (some #{"description"} clear))          :description-set-and-cleared
                    (and (not creating?)
                         (empty? ops)
                         (empty? clear)
                         (not-any? #(contains? args %) (conj plain-attribute-keys :collection_id)))
                    :no-changes)]
    (when problem
      (invalid-request! {:problem problem}))))

(defn- check-op-sources!
  "Throws [[dashboard-op-rejected!]] unless each of the [[chart-ops]] in `ops` has one source, and a chart one a name.
  The `dashboard-id` is the dashboard being edited, or nil on a create."
  [dashboard-id ops]
  (doseq [[idx {op-name :op :keys [card_id chart_id] :as op}] (map-indexed vector ops)
          :when (chart-ops op-name)
          :let  [code (cond
                        (and card_id chart_id)                    ::card-and-chart
                        (not (or card_id chart_id))               ::no-card-source
                        (and chart_id (not (contains? op :name))) ::chart-without-name)]
          :when code]
    (dashboard-op-rejected! (cond-> {:code     code
                                     :data     {}
                                     :op-index idx
                                     :op-name  op-name}
                              dashboard-id (assoc :dashboard-id dashboard-id)))))

(defn- placed-card-ids
  "The ids of the saved questions `ops` put on the dashboard, as cards or as series, each once."
  [ops]
  (into []
        (comp (mapcat (fn [{op-name :op :keys [card_id series card_ids]}]
                        (case op-name
                          ("add_card" "replace_card") (cons card_id series)
                          "set_series"                card_ids
                          nil)))
              ;; The lookups that judge these take only ids. The ops compiler rejects any other value.
              (filter pos-int?)
              (distinct))
        ops))

(defn- final-parameters
  "The filters in `stored`, a map of filter id to filter, by id, as `ops` leave them."
  [stored ops]
  (reduce (fn [params {op-name :op :keys [parameter_id] :as op}]
            (case op-name
              "add_parameter"    (assoc params parameter_id (dissoc op :op :parameter_id))
              "update_parameter" (cond-> params
                                   (contains? params parameter_id)
                                   (update parameter_id dashboard-ops/updated-parameter op))
              "remove_parameter" (dissoc params parameter_id)
              params))
          stored
          ops))

(defn- source-card-ids
  "The ids of the questions that `ops` make a filter of `dashboard`, nil on a create, take its values from.
  A question the filter already took its values from is left out, so renaming that filter doesn't judge it again."
  [dashboard ops]
  (let [stored (u/index-by :id (:parameters dashboard))]
    (into []
          (comp (keep (fn [[id param]]
                        (let [card (dashboard-ops/source-card-id param)]
                          ;; As in [[placed-card-ids]], a value that isn't an id is left to the ops compiler.
                          (when (and (pos-int? card)
                                     (not= card (some-> (get stored id) dashboard-ops/source-card-id)))
                            card))))
                (distinct))
          (final-parameters stored ops))))

(defn- saved-by-this-conversation?
  "Whether `card` is live, outside any document, saved from a chart of this conversation, and over curated content.
  The conversation is no proof of curation, as the card may have been saved while curation was off, so its query is
  judged again, as [[save-entity/savable-chart]] judges a chart's."
  [card]
  (let [conversation-id (shared/current-conversation-id)]
    (and conversation-id
         (= conversation-id (:metabot_conversation_id card))
         ;; Curation never counts an archived or document card, and the writer refuses a document card only as a
         ;; dashcard's own card, not as a series.
         (not (:archived card))
         (nil? (:document_id card))
         ;; A stored query that can't be parsed reads back as `{}`, which can't be judged, so it isn't curated.
         (some-> (not-empty (:dataset_query card)) curation/curated-query?))))

(defn- check-cards-curated!
  "Under [[shared/curated-only?]], throws [[cards-not-curated!]] unless every saved question `ops` use is curated.
  That covers each question they place, and each one they make a filter of `dashboard` take its values from.
  A question that is [[saved-by-this-conversation?]] counts as curated.
  The dashboard itself is a destination, so it needn't be curated. A question the user can't read is left to the ops
  compiler, which reports it as unknown, so the refusal doesn't reveal whether it is curated."
  [dashboard ops]
  (when (shared/curated-only?)
    (when-let [card-ids (seq (distinct (concat (placed-card-ids ops) (source-card-ids dashboard ops))))]
      (let [curated   (curation/curated-ids (map #(vector "card" %) card-ids))
            uncurated (into [] (remove #(contains? curated ["card" %])) card-ids)
            refused   (into []
                            (comp (remove saved-by-this-conversation?)
                                  (map :id))
                            (mi/readable (metabot.db/cards-with-ids uncurated)))]
        (when (seq refused)
          (cards-not-curated! {:card-ids refused}))))))

(defn- check-cards-not-in-other-dashboards!
  "Throws [[cards-in-other-dashboards!]] when `ops` place a question saved inside a dashboard other than `dashboard`,
  nil on a create. The writer refuses those with no reason the model could act on.
  As in the writer, a question `dashboard` already shows, as a card or a series, may stay. A question the user can't
  read is left to the ops compiler, which reports it as unknown."
  [dashboard ops]
  (when-let [card-ids (seq (placed-card-ids ops))]
    (when-let [foreign (seq (filter #(and (not= (:dashboard_id %) (:id dashboard))
                                          (mi/can-read? %))
                                    (t2/hydrate (metabot.db/dashboard-questions (vec card-ids)) :can_read)))]
      (let [shown   (into #{}
                          (mapcat (fn [{:keys [card_id series]}] (cons card_id (map :id series))))
                          (some-> dashboard (t2/hydrate [:dashcards :series]) :dashcards))
            refused (into []
                          (comp (remove (comp shown :id))
                                (map (fn [{:keys [id dashboard_id]}] {:card-id id, :dashboard-id dashboard_id})))
                          (sort-by :id foreign))]
        (when (seq refused)
          (cards-in-other-dashboards! {:cards refused}))))))

;;; --------------------------------------------------- Charts -----------------------------------------------------

(defn- requested-charts
  "The charts the ops name, in order, each `{:chart-id :name :dataset_query :display :visualization_settings}`.
  Each must be one [[save-entity/savable-charts]] accepts. A chart that several ops name takes the name from the first."
  [ops]
  (let [ops (->> ops (filter :chart_id) (m/distinct-by :chart_id) vec)]
    (mapv (fn [{:keys [chart_id] :as op} chart]
            (assoc chart :chart-id chart_id :name (:name op)))
          ops
          (when (seq ops)
            (save-entity/savable-charts (mapv :chart_id ops))))))

(defn- custom-column-names
  "The name of each custom column of the MBQL 5 `stages`, in order, with the names in the stages of their joins."
  [stages]
  ;; An MBQL 5 clause is `[tag options & args]`, and an expression keeps its name in its options.
  (mapv (fn [{:keys [expressions joins]}]
          [(mapv (comp :lib/expression-name second) expressions)
           (mapv (comp custom-column-names :stages) joins)])
        stages))

(defn- comparable-query
  "A value equal for two forms of the same query, such as a chart's query and the question saved from it."
  [query]
  ;; The results cache's key: its canonical form drops uuids and names each aggregation ref by index, in every stage.
  ;; It also drops the name of each custom column, which the question shows, so the names go with it.
  (let [query (lib-be/normalize-query nil query)]
    [(vec (lib-be/query-hash query))
     (custom-column-names (:stages query))]))

(defn- reusable-card
  "A question among `cards`, the questions of the dashboard saved from the chart in this conversation, oldest first,
  that holds `dataset-query` shown as `display`, or nil."
  [cards dataset-query display]
  ;; The viewing context names a chart after the saved question the user is viewing, so the same chart id can hold
  ;; an edited query or display on a later turn. Matching both keeps that edit from being dropped for the old question.
  (let [wanted (comparable-query dataset-query)]
    (some (fn [{:keys [dataset_query] :as card}]
            (when (and (= (keyword display) (keyword (:display card)))
                       (= wanted (comparable-query dataset_query)))
              card))
          cards)))

(defn- reused-chart
  "The `{:chart-id :card-id}` of `chart` when [[reusable-card]] finds one of `cards`, the questions of the dashboard
  saved from it in this conversation, with `:kept-name` the question's name when the chart asked for another, or nil."
  [cards {:keys [chart-id name dataset_query display]}]
  (when-let [reused (reusable-card cards dataset_query display)]
    (cond-> {:chart-id chart-id, :card-id (:id reused)}
      (not= name (:name reused)) (assoc :kept-name (:name reused)))))

(defn- save-charts!
  "Saves each of `charts` as a question of the dashboard with `dashboard-id` and returns `{:chart-id :card-id :card}`
  of each in order, reusing without a `:card` a question saved from the same chart with the same query and display in
  this conversation, whose kept name is `:kept-name` when the chart asked for another."
  [dashboard-id charts]
  (let [conversation-id (shared/current-conversation-id)
        chart-cards     (when (and conversation-id (seq charts))
                          (group-by :metabot_chart_id
                                    (metabot.db/conversation-dashboard-chart-questions
                                     conversation-id (mapv :chart-id charts) dashboard-id)))
        reused          (mapv #(reused-chart (get chart-cards (:chart-id %)) %) charts)
        new-charts      (into [] (keep-indexed (fn [i chart] (when-not (nth reused i) chart))) charts)
        cards           (when (seq new-charts)
                          (queries.card/create-cards!
                           (mapv (fn [{:keys [name dataset_query display visualization_settings]}]
                                   (queries.card/new-card-row {:name                   name
                                                               :dataset_query          dataset_query
                                                               :display                display
                                                               :visualization_settings (or visualization_settings {})
                                                               :dashboard_id           dashboard-id}
                                                              api/*current-user-id*))
                                 new-charts)))
        created         (mapv (fn [{:keys [chart-id]} card] {:chart-id chart-id, :card-id (:id card), :card card})
                              new-charts cards)]
    (when (and conversation-id (seq created))
      (queries.card/link-to-metabot-conversation! conversation-id (mapv (juxt :card-id :chart-id) created)))
    (let [id->created (zipmap (map :chart-id created) created)]
      (mapv (fn [chart reused] (or reused (id->created (:chart-id chart)))) charts reused))))

(defn- with-card-ids
  "The ops in `ops`, with each `chart_id` replaced by the id of the question saved from it.
  That is the shape the shared op schema takes."
  [ops chart-id->card-id]
  (mapv (fn [op]
          (if (chart-ops (:op op))
            (cond-> (dissoc op :chart_id :name)
              (:chart_id op) (assoc :card_id (chart-id->card-id (:chart_id op))))
            op))
        ops))

;;; --------------------------------------------------- Saving -----------------------------------------------------

(defn- dashboard-attrs
  "The dashboard attributes `args` set. A create without a `collection_id` goes to the personal collection."
  [{:keys [clear] :as args} creating?]
  (cond-> (select-keys args plain-attribute-keys)
    (contains? args :collection_id)
    (assoc :collection_id (let [id (:collection_id args)] (when-not (= "root" id) id)))

    (and creating? (not (contains? args :collection_id)))
    (assoc :collection_id (save-entity/personal-collection-id))

    (some #{"description"} clear)
    (assoc :description nil)))

(def ^:private dashboard-locks
  "The locks [[save!]] takes, striped by dashboard id."
  (vec (repeatedly 64 #(Object.))))

(defn- dashboard-lock
  "The lock for the dashboard with `dashboard-id`."
  ^Object [dashboard-id]
  (nth dashboard-locks (mod dashboard-id (count dashboard-locks))))

(defn- save-in-transaction!
  "Saves the change as [[save!]] does, once it holds the dashboard's lock."
  [dashboard attrs ops charts]
  (t2/with-transaction [_conn]
    (let [current      (when dashboard
                         (-> (or (metabot.db/dashboard (:id dashboard))
                                 (recoverable.common/not-found! {:kind :dashboard, :id (:id dashboard)}))
                             (t2/hydrate [:dashcards :series :card] :tabs)))
          ;; A parallel call may have trashed it since the first read.
          _            (some-> current (check-not-trashed! attrs))
          ;; Judged against the reread, as a parallel call may have changed a filter this call's ops merge into.
          _            (check-cards-curated! current ops)
          ;; A dashboard question needs its dashboard, so a create with charts saves the dashboard first.
          created      (when (and (nil? current) (seq charts))
                         (:dashboard (dashboard-write/write! {:attrs attrs})))
          target       (or current created)
          saved-charts (save-charts! (:id target) charts)
          ops          (with-card-ids ops (into {} (map (juxt :chart-id :card-id)) saved-charts))
          written      (dashboard-write/write! (cond-> {:ops ops}
                                                 target        (assoc :dashboard target)
                                                 (not created) (assoc :attrs attrs)))]
      (assoc written :before current :saved-charts saved-charts))))

(defn- save!
  "Saves the change to `dashboard`, nil on a create, and returns `{:before :dashboard :effects :saved-charts}`.
  The dashboard is reread before it is changed, and `:before` is that reread, nil on a create.
  The saved dashboard and its effects are as [[dashboard-write/write!]] returns them.
  Everything is saved in one transaction, the charts' questions included."
  [dashboard attrs ops charts]
  ;; The tool calls of one model step run in parallel, and ops save a full-replacement layout. So an edit holds the
  ;; dashboard's lock until it commits, and compiles against the dashboard as it is then. Otherwise a parallel edit's
  ;; cards would be deleted, or one chart saved twice. The lock is per JVM, which covers one conversation's calls.
  ;; A create has no layout for a parallel call to overwrite, so it takes no lock, and creates don't wait on each other.
  (if dashboard
    (let [lock (dashboard-lock (:id dashboard))]
      (locking lock
        (save-in-transaction! dashboard attrs ops charts)))
    (save-in-transaction! dashboard attrs ops charts)))

;;; -------------------------------------------------- Results -----------------------------------------------------

(defn- xml-attrs
  "The keys and values in `kvs` rendered as XML attributes, leaving out nil values."
  [& kvs]
  (str/join (for [[k v] (partition 2 kvs)
                  :when (some? v)]
              (str " " (name k) "=\"" (llm-shape/escape-xml (str v)) "\""))))

(defn- card-shown-fn
  "A predicate on the cards of `dashcards`: whether the result may show a card's id, name and display.
  The user must be able to read it, which is answered for the cards together. Under [[shared/curated-only?]] it must
  also be curated, or saved from a chart of this conversation: one in `saved-charts`, or one an earlier call saved.
  Such a card isn't curated: its id and name are shown because this conversation saved them, and a tool that later
  uses the card judges it again."
  [dashcards saved-charts]
  (let [readable (into #{} (map :id) (mi/readable (into [] (keep :card) dashcards)))]
    (if-not (shared/curated-only?)
      #(contains? readable (:id %))
      (let [card-ids        (into #{} (keep (comp :id :card)) dashcards)
            curated         (if (seq card-ids)
                              (curation/curated-ids (map #(vector "card" %) card-ids))
                              #{})
            charts          (into #{} (map :card-id) saved-charts)
            conversation-id (shared/current-conversation-id)]
        (fn [{card-id :id :as card}]
          (and (contains? readable card-id)
               (or (contains? charts card-id)
                   (and conversation-id (= conversation-id (:metabot_conversation_id card)))
                   (contains? curated ["card" card-id]))))))))

(defn- dashcard-xml
  "One dashcard of a saved dashboard. A card that `card-shown?` refuses shows its slot only."
  [card-shown? {:keys [id card row col size_x size_y visualization_settings all_tabs]}]
  (let [readable (when (and card (card-shown? card)) card)]
    (str "<dashcard"
         (xml-attrs :dashcard_id id
                    :all_tabs all_tabs
                    :card_id (:id readable)
                    :name (:name readable)
                    :display (some-> (or (:display readable)
                                         (get-in visualization_settings [:virtual_card :display]))
                                     name)
                    :row row :col col :size_x size_x :size_y size_y)
         "/>")))

(defn- dashboard-lines
  "The lines of the saved dashboard `dash`: its tabs, dashcards with their layout, and filters with the dashcards
  they connect to. The `saved-charts` are the charts this call saved, which [[card-shown-fn]] shows.
  When the dashboard has tabs, a dashcard with no tab is listed before them, marked `all_tabs`, as in the frontend
  and `read_resource`'s items read."
  ;; The `dashcard_id`, `tab_id` and `all_tabs` attributes match `read_resource`'s items read, and the `<filter>`
  ;; element matches its dashboard details read. The layout differs: dashcards nest under their `<tab>`, and a
  ;; question's id is `card_id`, the name the ops take.
  [{:keys [id name description tabs dashcards parameters]} saved-charts]
  (let [by-tab      (group-by :dashboard_tab_id (sort-by (juxt :row :col) dashcards))
        card-shown? (card-shown-fn dashcards saved-charts)
        card-lines  (fn [indent dcs] (for [dc dcs] (str indent (dashcard-xml card-shown? dc))))]
    [(str "  <dashboard" (xml-attrs :id id :name name) ">")
     (when description
       (str "    <description>" (llm-shape/escape-xml-content description) "</description>"))
     (if (seq tabs)
       ;; A dashcard from before the dashboard had tabs has no tab, and the frontend shows it on every tab
       ;; (`getVisibleCards`), so it comes before the tabs, marked `all_tabs`, as in the items read.
       [(card-lines "    " (map #(assoc % :all_tabs true) (get by-tab nil)))
        (for [{tab-id :id tab-name :name} (sort-by :position tabs)]
          [(str "    <tab" (xml-attrs :tab_id tab-id :name tab-name) ">")
           (card-lines "      " (get by-tab tab-id))
           "    </tab>"])]
       (card-lines "    " (get by-tab nil)))
     (for [parameter (entity-details/with-filter-connections parameters dashcards)]
       (str "    " (llm-shape/dashboard-filter->xml parameter)))
     "  </dashboard>"]))

(defn- action
  "What saving `attrs` did to `dashboard`, which is nil on a create.
  One of `\"created\"`, `\"updated\"`, `\"trashed\"` or `\"restored\"`.
  Trashing and restoring are judged by whether the dashboard was in the trash."
  [dashboard {:keys [archived]}]
  (cond
    (nil? dashboard)                              "created"
    (and archived (not (:archived dashboard)))    "trashed"
    (and (false? archived) (:archived dashboard)) "restored"
    :else                                         "updated"))

(def ^:private opening-profiles
  "The profiles whose frontend opens the dashboard after a create, edit or restore.
  NLQ Metabot only links it."
  #{:internal :internal-sql})

(defn- dropped-connections-text
  "The lines telling the model which filters lost connections in `dropped`, naming each filter from `parameters`, and
  what it can do about them."
  [parameters dropped]
  (let [parameter-name (into {} (map (juxt :id :name)) parameters)
        dashcards-text (fn [connections]
                         (let [ids (distinct (map :dashcard_id connections))]
                           (str (if (next ids) "dashcards " "dashcard ") (ids-text ids))))]
    [(for [[parameter-id connections] (group-by :parameter_id dropped)
           :let [{series true, cards false} (group-by (comp boolean :series) connections)]]
       (str "The " (pr-str (or (parameter-name parameter-id) parameter-id)) " filter is no longer connected to "
            (str/join " or to "
                      (cond-> []
                        (seq cards)  (conj (dashcards-text cards))
                        ;; A series is named by its dashcard, not its card: [[card-shown-fn]] judges only each
                        ;; dashcard's own card, so a series card's name could show one the user can't read, or one
                        ;; that isn't curated.
                        (seq series) (conj (str "the series on " (dashcards-text series)))))
            "."))
     (when (some (complement :series) dropped)
       "Connect a dashcard again with `wire_parameter` if its card has the field.")
     ;; `write_dashboard` leaves out `patch_dashcard`, the only op that can connect a filter to a series card.
     (when (some :series dropped)
       "You can't connect a filter to a series again.")
     "Tell the user about any you don't connect again."]))

(defn- archived-subscriptions-text
  "The lines telling the model which of `subscriptions`, the `:archived-subscriptions` effect of
  [[dashboard-write/write!]], the save archived, and what to tell the user.
  A subscription the user can't read is counted, not described."
  [subscriptions]
  ;; The creator's name, filter names and channel types are stored values that could carry instructions, so channels
  ;; show by fixed labels and names are quoted.
  (let [channel-label  {:email "email", :slack "Slack", :http "webhook"}
        filter-label   (fn [{:keys [id name]}]
                         (pr-str (if (str/blank? name) id name)))
        describe       (fn [{:keys [creator-name channels recipient-count parameters]}]
                         (str "  - A subscription created by " (pr-str (str creator-name))
                              (if-let [labels (seq (keep channel-label channels))]
                                (str " by " (str/join " and " labels) " to " recipient-count " "
                                     (u/format-plural recipient-count "recipient"))
                                " with no recipients")
                              ", which used " (str/join ", " (map filter-label parameters))))
        {readable   true
         unreadable false} (group-by :readable? subscriptions)
        {broken true
         caused false}     (group-by :already-broken? readable)]
    [(when (seq caused)
       (cons "The change removed filters that these subscriptions set values for, so they were archived:"
             (map describe caused)))
     (when (seq broken)
       (cons "These subscriptions already used filters the dashboard no longer had, and were archived too:"
             (map describe broken)))
     (when (seq unreadable)
       ;; Unreadable ones aren't split into caused and already-broken, so the line says either could apply.
       (let [n (count unreadable)]
         (str "The change " (when (seq readable) "also ") "archived " n " " (u/format-plural n "subscription")
              " the user can't see, which used filters the dashboard doesn't have. This change may have removed "
              "them, or they were missing before.")))
     (str "Tell the user. " (appearance/application-name) " notifies each subscription's creator and the dashboard's "
          "creator, when email is set up. Restoring the dashboard from its History doesn't bring the subscriptions "
          "back.")]))

(defn- result
  "The tool result for a save: the `dashboard` and `effects` [[dashboard-write/write!]] returned, the `action` the save
  took, the `saved-charts` it saved, and the `profile-id` of the Metabot that made it."
  [{{:keys [id name collection_id parameters] :as dashboard}                 :dashboard
    {:keys [pushed-dashcard-ids dropped-connections archived-subscriptions]} :effects
    :keys                                                                    [action saved-charts profile-id]}]
  ;; Trashing doesn't navigate, so a trashed dashboard the user is viewing stays in view.
  (let [open?       (and (not= "trashed" action) (contains? opening-profiles profile-id))
        link        (str "metabase://dashboard/" id)
        layout?     (contains? #{"created" "updated"} action)
        chart-pairs (for [{:keys [chart-id card-id]} saved-charts]
                      {:chart_id chart-id, :card_id card-id})
        output      (te/lines
                     (str "<dashboard_saved" (xml-attrs :action action :url link) ">")
                     (str "  <collection"
                          (xml-attrs :id collection_id :name (save-entity/collection-name collection_id))
                          "/>")
                     (when (seq chart-pairs)
                       ["  <saved_charts>"
                        (for [{:keys [chart_id card_id]} chart-pairs]
                          (str "    <chart" (xml-attrs :chart_id chart_id :card_id card_id) "/>"))
                        "  </saved_charts>"])
                     (when layout?
                       (dashboard-lines dashboard saved-charts))
                     "</dashboard_saved>"
                     (case action
                       "trashed"  "Tell the user you moved it to the trash, and that they can restore it from there."
                       "restored" "Tell the user you restored it."
                       "Tell the user what you changed and where the dashboard is saved.")
                     (for [{:keys [chart-id card-id kept-name]} saved-charts
                           :when kept-name]
                       (str "Chart " chart-id " was already saved here as question " card-id ", so it kept its name "
                            (quoting/quoted kept-name) ". Use that name when you tell the user."))
                     (when (seq pushed-dashcard-ids)
                       (str (if (next pushed-dashcard-ids) "Cards " "Card ") (ids-text pushed-dashcard-ids)
                            " moved down to make room for the cards you placed. Mention it to the user."))
                     (when (seq dropped-connections)
                       (dropped-connections-text parameters dropped-connections))
                     (when (seq archived-subscriptions)
                       (archived-subscriptions-text archived-subscriptions))
                     (str "Link it as " (te/link name link) "."))]
    {:output            output
     :structured-output {:result-type  :dashboard-saved
                         :dashboard-id id
                         :action       action}
     :data-parts        [(streaming/dashboard-saved-part
                          {:dashboard_id  id
                           :action        action
                           :name          name
                           :url           (str "/dashboard/" id)
                           :collection_id collection_id
                           :open          open?
                           :saved_charts  (vec chart-pairs)})]}))

;;; ---------------------------------------------------- Tool ------------------------------------------------------

(def ^:private tool-description
  "Describe how to call `write_dashboard`."
  (te/lines
   (str "Create, edit, trash or restore a dashboard. Each call saves at once; don't ask the user to confirm first."
        " If any op fails, nothing is saved.")
   ""
   "- Create: omit `dashboard_id` and pass `name`. Add all the charts or questions in one call with `ops`."
   "- Edit: pass `dashboard_id` with what changes."
   "- Trash or restore: pass `dashboard_id` and `archived`, with no `ops`."
   ""
   "Before your first call, load the `write-dashboard` skill for the grid, layout and filter rules."
   "Tell the user what changed and link the dashboard."))

(defrecord WriteDashboardTool []
  tools/Tool
  (declaration [_]
    {:name            "write_dashboard"
     :description     tool-description
     :scope           scope/agent-content-write
     :args            args-schema
     :metabot/writes? true})

  (handle [_ args {:keys [profile-id]}]
    (let [{:keys [dashboard_id ops] :as args} (cond-> (u/remove-nils args)
                                                (:ops args) (update :ops (partial mapv u/remove-nils)))
          ;; Who may write is checked before anything about the payload.
          dashboard (target-dashboard args)
          attrs     (dashboard-attrs args (nil? dashboard))]
      (when (contains? attrs :collection_id)
        (check-collection-writable! (:collection_id attrs) (nil? dashboard)))
      (check-request! args)
      (check-op-sources! dashboard_id ops)
      (check-cards-not-in-other-dashboards! dashboard ops)
      (let [charts (requested-charts ops)
            {:keys [before] :as saved}
            (save-entity/do-with-save-rejections
             #(do-with-op-errors dashboard_id (fn [] (save! dashboard attrs ops charts))))]
        (result (assoc saved :action (action before attrs) :profile-id profile-id))))))

(def write-dashboard-tool
  "Create, edit, trash or restore a dashboard, saving charts from this conversation onto it."
  (->WriteDashboardTool))
