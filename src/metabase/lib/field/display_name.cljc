(ns metabase.lib.field.display-name
  "Helper for the display names of columns that is used in both [[metabase.lib.card]] and [[metabase.lib.field]]."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.lib.binning :as lib.binning]
   [metabase.lib.temporal-bucket :as lib.temporal-bucket]
   [metabase.util.malli :as mu]))

(mu/defn remove-replaced-bucket-name :- :map
  "Return `col` without the name of its earlier unit or binning at the end of its display names, if `temporal-unit` or
  `binning` replaces it."
  [{:keys [inherited-temporal-unit semantic-type], :lib/keys [original-binning], :as col} :- :map
   temporal-unit                                                                          :- [:maybe :keyword]
   binning                                                                                :- [:maybe :map]]
  (let [suffix (cond
                 ;; `:default` groups by nothing, so the earlier unit stays
                 (and temporal-unit (not= temporal-unit :default) inherited-temporal-unit)
                 (lib.temporal-bucket/ensure-ends-with-temporal-unit "" inherited-temporal-unit)

                 (and binning original-binning)
                 (lib.binning/ensure-ends-with-binning "" original-binning semantic-type))
        remove-suffix (fn [display-name]
                        (cond-> display-name
                          (and suffix display-name (str/ends-with? display-name suffix))
                          (subs 0 (- (count display-name) (count suffix)))))]
    (-> col
        (m/update-existing :display-name remove-suffix)
        (m/update-existing :lib/original-display-name remove-suffix))))
