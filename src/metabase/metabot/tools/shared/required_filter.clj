(ns metabase.metabot.tools.shared.required-filter
  "A Table's required filter and default segment as an agent reads them in the Table's details."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.lib.core :as lib]))

(defn- note
  "What an agent has to do for new queries on the Table, in a few sentences."
  [field field-name default-filter segment]
  (str/join " " (cond-> []
                  field
                  (conj (format "Queries on this table must filter on the field \"%s\" (id %d)." field-name (:id field)))

                  (and field default-filter)
                  (conj (format "When a new query has no filter on it, the server adds the filter \"%s\"."
                                default-filter))

                  (and field (not default-filter))
                  (conj "There is no default value, so add a filter on it yourself.")

                  segment
                  (conj (format (str "New queries on this table start with the segment \"%s\" (id %d): add it, "
                                     "and leave it out only when the user asks for all rows.")
                                (:name segment) (:id segment))))))

(defn table-rule-details
  "The rule that new queries on the Table that `table-query` reads get, or nil when the Table has none in effect:
  `:required_filter` with the field and the default filter when there is one, `:default_segment`, and a `:note` that
  tells the agent what to do. Reads nothing more when the Table has no rule."
  [table-query]
  (when-let [{:keys [field default-filter segment]} (lib/required-filter-rule table-query)]
    (let [field-name   (some->> field (lib/display-name table-query))
          default-text (some->> default-filter (lib/display-name table-query))]
      (m/assoc-some {:note (note field field-name default-text segment)}
                    :required_filter (when field
                                       (m/assoc-some {:field_id           (:id field)
                                                      :field_name         (:name field)
                                                      :field_display_name field-name}
                                                     :default_filter default-text))
                    :default_segment (when segment
                                       {:id (:id segment), :name (:name segment)})))))
