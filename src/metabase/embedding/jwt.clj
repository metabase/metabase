(ns metabase.embedding.jwt
  (:require
   [buddy.core.codecs :as codecs]
   [buddy.sign.jwt :as jwt]
   [clojure.string :as str]
   [metabase.api.common :as api]
   [metabase.embedding.settings :as embedding.settings]
   [metabase.util.i18n :refer [trs tru]]
   [metabase.util.json :as json]
   [ring.util.codec :as codec]))

(set! *warn-on-reflection* true)

(def EncodedToken
  "Malli schema for a JWT token"
  [:string {:api/regex #"[A-Za-z0-9-_=]+\.[A-Za-z0-9-_=]+\.?[A-Za-z0-9-_.+=]*"}])

(defn- jwt-header
  "Parse a JWT `message` and return the header portion."
  [^String message]
  (let [[header] (str/split message #"\.")]
    (json/decode+kw (codecs/bytes->str (codec/base64-decode header)))))

(defn- check-valid-alg
  "Check that the JWT `alg` isn't `none`. `none` is valid per the standard, but for obvious reasons we want to make sure
  our keys are signed. Unfortunately, I don't think there's an easy way to do this with the JWT library we use, so
  manually parse the token and check the alg."
  [^String message]
  (let [{:keys [alg]} (jwt-header message)]
    (when-not alg
      (throw (Exception. (trs "JWT is missing `alg`."))))
    (when (= alg "none")
      (throw (Exception. (trs "JWT `alg` cannot be `none`."))))))

(defn- stringify-slug-keys
  "Normalize the `:params` and `:_embedding_params` slug maps of decoded `claims` back to string keys."
  [claims]
  (cond-> claims
    (map? (:params claims))            (update :params update-keys name)
    (map? (:_embedding_params claims)) (update :_embedding_params update-keys name)))

(defn- decode-preview-token [message]
  ;; We trust the admin session; this unsecured token only carries preview data.
  ;; Public embedding still rejects alg none.
  (let [[_header payload signature :as parts] (str/split message #"\." -1)]
    (when-not (and (= 3 (count parts))
                   (= :none (:alg (jwt/decode-header message)))
                   (= "" signature))
      (throw (Exception. "Preview tokens must use alg none and an empty signature.")))
    (json/decode+kw (codecs/bytes->str (codecs/b64->bytes payload true)))))

(defn unsign
  "Parse a \"signed\" (base-64 encoded) JWT and return a Clojure representation. Check that the signature is
  valid (i.e., check that it was signed with `embedding-secret-key`) and it's otherwise a valid JWT (e.g., not
  expired), or throw an Exception."
  [^String message]
  (when (seq message)
    (try
      (check-valid-alg message)
      (stringify-slug-keys
       (jwt/unsign message
                   (or (embedding.settings/embedding-secret-key)
                       (throw (ex-info (tru "The embedding secret key has not been set.") {:status-code 400})))
                   ;; The library will reject tokens with a created at timestamp in the future, so to account for clock
                   ;; skew tell the library to allow for 60 seconds of leeway
                   {:leeway 60}))
      ;; if `jwt/unsign` throws an Exception rethrow it in a format that's friendlier to our API
      (catch Throwable e
        (throw (ex-info (ex-message e) {:status-code 400}))))))

(defn unsign-for-preview
  "Read a token for embed previews only. The admin session authorizes the request.
  The token carries data only and must use `alg: none` with an empty signature.
  Never call this function from a public route."
  [^String message]
  (api/check-superuser)
  (when (seq message)
    (try
      (stringify-slug-keys (decode-preview-token message))
      (catch Throwable e
        (throw (ex-info (ex-message e) {:status-code 400}))))))

(defn get-in-unsigned-token-or-throw
  "Find `keyseq` in the `unsigned-token` (a JWT token decoded by `unsign`) or throw a 400."
  [unsigned-token keyseq]
  (or (get-in unsigned-token keyseq)
      (throw (ex-info (tru "Token is missing value for keypath {0}" keyseq) {:status-code 400}))))
