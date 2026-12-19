(ns metabase.util.malli.decoder
  "Decoding of JSON values, such as request parameters and serialized entities, by their schemas."
  (:require
   [malli.core :as mc]
   [malli.transform :as mtx]
   [metabase.util.malli.registry :as mr]))

(def ^:private decode-transformers
  "The transformations of a decoded value in execution order, but stripping the keys a map doesn't declare."
  [(mtx/string-transformer)
   (mtx/json-transformer)
   (mtx/default-value-transformer)
   {:name :api}
   {:name :normalize}])

(def decode-transformer
  "The transformations of a decoded value in execution order."
  (apply
   mtx/transformer
   (conj decode-transformers
         ;; A param map drops the keys it doesn't declare instead of rejecting them, so a client sending a field
         ;; the endpoint has no use for is still served -- which in turn means every key an endpoint reads has to be
         ;; declared, at every level of nesting. A `{:closed false}` map opts out, for values we deliberately pass
         ;; through as they arrived: a query, viz settings, database details, a settings bag.
         ;;
         ;; Runs last: `:normalize` renames keys into the ones the schema declares, so stripping any earlier would
         ;; drop them before they are recognized.
         (mtx/strip-extra-keys-transformer))))

(defn decoder
  "Cached decoder for `schema`."
  [schema]
  (mr/cached ::decoder schema #(mc/decoder schema decode-transformer)))

(defn decoder-keeping-extra-keys
  "Cached decoder for `schema` like [[decoder]] that keeps the keys a map doesn't declare, for a value that must be
  checked against `schema` as it is, such as the output of an export."
  [schema]
  (mr/cached ::decoder-keeping-extra-keys schema #(mc/decoder schema (apply mtx/transformer decode-transformers))))
