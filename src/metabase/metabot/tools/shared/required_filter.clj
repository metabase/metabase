(ns metabase.metabot.tools.shared.required-filter
  "A Table's required filter and default segment as an agent reads them in the Table's details."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.lib.core :as lib]))

(defn- note
  "What an agent has to do for new queries on the Table, in a few sentences. `required-filter` is nil when the Table has
  no required field or the user cannot see it. `segment-ref` returns the text that identifies `segment` in a query."
  [field {:keys [field_id field_display_name default_filter] :as required-filter} segment segment-ref]
  (str/join " " (cond-> []
                  field
                  (conj (str "Queries on this table must have a filter or segment in the first stage. A filter can be "
                             "on any column."))

                  required-filter
                  (conj (format "The preferred column is \"%s\" (id %d)." field_display_name field_id))

                  default_filter
                  (conj (format (str "New queries on this table start with the default filter \"%s\": add it, and "
                                     "leave it out only when the user asks for other rows. The query-building tools "
                                     "add it back when the first stage has no filter or segment, so a query for all "
                                     "rows needs another filter. The query of a saved question must contain a filter "
                                     "or segment.")
                                default_filter))

                  (and field (not default_filter))
                  (conj (str "The query-building tools add no filter, so add "
                             (if segment "the segment below or another filter." "one yourself.")))

                  segment
                  (conj (format (str "New queries on this table start with the segment \"%s\" (%s): add it, "
                                     "and leave it out only when the user asks for all rows.")
                                (:name segment) (segment-ref segment))))))

(defn table-rule-details
  "The rule that new queries on the Table that `table-query` reads get, or nil when the Table has none in effect:
  `:required_filter` with the field and the default filter when there is one, `:default_segment`, and a `:note` that
  tells the agent what to do. `visible-field?` says whether the current user can see a column. A required field that
  the user cannot see gets no `:required_filter`, and the note names no part of it. `segment-ref` returns the default
  segment's id for the note, in the form that the caller's query tools take. Reads nothing more when the Table has no
  rule."
  [table-query visible-field? segment-ref]
  (when-let [{:keys [field default-filter segment]} (lib/required-filter-rule table-query)]
    (let [required-filter (when (some-> field visible-field?)
                            (m/assoc-some {:field_id           (:id field)
                                           :field_name         (:name field)
                                           :field_display_name (lib/display-name table-query field)}
                                          :default_filter (some->> default-filter (lib/display-name table-query))))]
      (m/assoc-some {:note (note field required-filter segment segment-ref)}
                    :required_filter required-filter
                    :default_segment (when segment
                                       {:id (:id segment), :name (:name segment)})))))
