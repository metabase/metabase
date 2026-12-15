(ns metabase.oauth-server.display
  "How an OAuth client, where it redirects, and its scopes are shown to a user."
  (:require
   [clojure.string :as str]
   [metabase.api-scope.core :as api-scope]
   [metabase.mcp.core :as mcp]
   [metabase.oauth-server.core :as oauth-server]
   [metabase.util :as u])
  (:import
   (java.net URI URISyntaxException)))

(set! *warn-on-reflection* true)

(def ^:private client-name-max-length 64)

(def ^:private ellipsis "\u2026")

(def ^:private invisible-characters
  "Control, format and line or paragraph separator characters: they are invisible, and some reorder or hide the text
  around them. Except the zero-width joiner and non-joiner, which emoji sequences and scripts such as Persian and the
  Indic ones need, and which neither reorder text nor hide it."
  #"[\p{Cc}\p{Cf}\p{Zl}\p{Zp}&&[^\u200C\u200D]]")

(def ^:private leading-or-trailing-blanks
  "Spaces of any width, no-break ones included, and joiners at either end of a name."
  #"^[\p{Zs}\u200C\u200D]+|[\p{Zs}\u200C\u200D]+$")

(def ^:private visible-character
  "A letter, number, symbol or punctuation mark, other than the Hangul fillers and the blank Braille pattern, which are
  letters and a symbol that show as nothing."
  #"[\p{L}\p{N}\p{S}\p{P}&&[^\u115F\u1160\u3164\uFFA0\u2800]]")

(defn- truncate
  "`s` cut to [[client-name-max-length]] code points, ending in an ellipsis when cut."
  [^String s]
  (if (> (.codePointCount s 0 (.length s)) client-name-max-length)
    (str (subs s 0 (.offsetByCodePoints s 0 (- client-name-max-length (count ellipsis)))) ellipsis)
    s))

(defn client-display-name
  "`client-name`, which the client chose itself at registration, as it is shown to users: without invisible characters,
  so it reads in the order it is stored and cannot reorder or hide the text around it, trimmed, and cut to the length
  shown to users, ending in an ellipsis when cut. Nil when nothing visible is left."
  [client-name]
  (let [shown (some-> client-name
                      (str/replace invisible-characters "")
                      (str/replace leading-or-trailing-blanks ""))]
    (when (and shown (re-find visible-character shown))
      (truncate shown))))

(def ^:private web-schemes #{"http" "https"})

(def ^:private web-uri-start #"(?i)^https?:")

(def ^:private web-uri #"(?i)https?:")

(def ^:private loopback-hosts
  "The hosts through which a redirect reaches an app on the user's own device over HTTP (RFC 8252 section 7.3)."
  #{"localhost" "127.0.0.1" "[::1]"})

(defn- private-use-scheme?
  "Whether `scheme` is a private-use scheme, a reverse domain name such as `com.example.app` (RFC 8252 section 7.1).
  The schemes through which a browser opens a website, such as `x-safari-https` or `firefox`, are not."
  [scheme]
  (str/includes? scheme "."))

(defn- redirect-destination
  "Where `redirect-uri` sends the user: `::local-app` for an app on their own device, which a loopback host or a
  private-use scheme reaches, else the host of a web redirect or of the web URI another scheme hands on, else the
  scheme with the URI's host, or alone when it has none. The scheme is also alone when the web URI it hands on has no
  host that can be read, or a different one once decoded. Nil for a URI that does not parse, has no scheme, or is
  itself a web URI with no host."
  [redirect-uri]
  (try
    (let [uri    (URI. redirect-uri)
          scheme (some-> (.getScheme uri) u/lower-case-en)
          host   (some-> (.getHost uri) u/lower-case-en)
          inner  (some-> (.getSchemeSpecificPart uri) (str/replace #"^//" ""))
          ;; whether the app that opens the scheme decodes the web URI is up to it, and that can change its host
          inners (filter #(re-find web-uri-start %) [(str/replace (.getRawSchemeSpecificPart uri) #"^//" "") inner])]
      (cond
        (nil? scheme)                           nil
        (web-schemes scheme)                    (if (loopback-hosts host) ::local-app host)
        ;; such as `microsoft-edge:https://example.com/cb`, which opens a browser at the web URI
        (seq inners)                            (let [destinations (distinct (map redirect-destination inners))]
                                                  (or (when-not (next destinations) (first destinations))
                                                      (str scheme ":")))
        (and (private-use-scheme? scheme)
             (not (some->> inner (re-find web-uri))))
        ::local-app
        ;; such as `x-safari-https://example.com/cb`, which opens a browser at `https://example.com/cb`
        host                                    (str scheme "://" host)
        :else                                   (str scheme ":")))
    (catch URISyntaxException _
      nil)))

(defn redirect-destinations
  "Where the redirect URIs `redirect-uris` send the user after they decide: `:local-app?` when any goes to an app on the
  user's own device, through a loopback host or a private-use scheme, and the distinct `:web-hosts` of the others, in
  order: the host of a web URI, else the scheme with its host. The host of a URI is the one it is parsed to, so
  userinfo cannot pass for it."
  [redirect-uris]
  (let [destinations (keep redirect-destination redirect-uris)]
    {:local-app? (boolean (some #{::local-app} destinations))
     :web-hosts  (into [] (comp (remove #{::local-app}) (distinct)) destinations)}))

(defn scope-descriptions
  "`scopes` as `{:scope :description :full-access?}` maps: the MCP scopes first, in their order, then the rest in the
  order given. A description is the scope's registered text, or the scope itself when it has none. `:full-access?`
  flags the full account access scope, so a view can warn about it without naming it."
  [scopes]
  (let [rank (zipmap (mcp/v2-scopes) (range))]
    (->> scopes
         ;; `sort-by` is stable, so unranked scopes keep their order
         (sort-by #(rank % (count rank)))
         (mapv (fn [s]
                 {:scope        s
                  :description  (or (some-> (api-scope/scope-description s) str) s)
                  :full-access? (= s oauth-server/full-access-scope)})))))
