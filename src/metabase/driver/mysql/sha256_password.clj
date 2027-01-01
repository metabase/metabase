(ns metabase.driver.mysql.sha256-password
  "A MariaDB client plugin for MySQL users who log in with `sha256_password`, which the 3.x client does not support.

  The client finds plugins with a `ServiceLoader` on its own classloader.
  Only the uberjar registers this one, because from source the class does not exist, and a registered class that is
  missing breaks every MySQL connection.
  When running from source, these users can't log in."
  (:gen-class
   :name metabase.driver.mysql.Sha256PasswordPluginFactory
   :implements [org.mariadb.jdbc.plugin.AuthenticationPluginFactory])
  (:require
   [clojure.string :as str])
  (:import
   (java.nio.charset StandardCharsets)
   (java.security PublicKey)
   (java.sql SQLException)
   (java.util Arrays)
   (org.mariadb.jdbc Configuration)
   (org.mariadb.jdbc.client Context ReadableByteBuf)
   (org.mariadb.jdbc.client.socket Reader Writer)
   (org.mariadb.jdbc.message.client AuthMoreRawPacket)
   (org.mariadb.jdbc.plugin AuthenticationPlugin)
   (org.mariadb.jdbc.plugin.authentication.standard CachingSha2PasswordPlugin)
   (org.mariadb.jdbc.util.constants Capabilities)))

(set! *warn-on-reflection* true)

(defn- send-bytes! [^Writer out ^Context context ^bytes bs]
  (.encode (AuthMoreRawPacket. bs) out context))

(defn- configured-public-key
  "The server's public key from the `serverRsaPublicKeyFile` option, which holds a path or the key itself."
  ^PublicKey [^String path-or-key]
  (if (str/includes? path-or-key "BEGIN PUBLIC KEY")
    (CachingSha2PasswordPlugin/generatePublicKey (.getBytes path-or-key StandardCharsets/US_ASCII))
    (CachingSha2PasswordPlugin/readPublicKeyFromFile path-or-key)))

(defn- secure-transport?
  "Whether the server expects the password itself, instead of the password encrypted with its public key."
  [^Configuration conf ^Context context]
  (or (.hasClientCapability context Capabilities/SSL)
      (some? (.localSocket conf))
      (some? (.pipe conf))))

(defn- send-encrypted-password!
  [^Writer out ^Context context ^PublicKey public-key ^String password ^bytes seed]
  (send-bytes! out context (CachingSha2PasswordPlugin/encrypt public-key password seed)))

(defn- authenticate!
  "Log in with `password`, and return the server's last packet, which the client checks for success or an error."
  ^ReadableByteBuf [^String password ^bytes seed ^Configuration conf ^Writer out ^Reader in ^Context context]
  (cond
    (or (nil? password) (.isEmpty password))
    (do (send-bytes! out context (byte-array 0))
        (.readReusablePacket in))

    ;; In the SSL modes that verify certificates, the client has already refused a server that it can't trust, as this
    ;; plugin is not `isMitMProof`. In trust mode it accepts any server, for its own plugins too.
    (secure-transport? conf context)
    (let [password-bytes (.getBytes password StandardCharsets/UTF_8)]
      (send-bytes! out context (Arrays/copyOf password-bytes (inc (alength password-bytes))))
      (.readReusablePacket in))

    (some? (.serverRsaPublicKeyFile conf))
    (do (send-encrypted-password! out context (configured-public-key (.serverRsaPublicKeyFile conf)) password seed)
        (.readReusablePacket in))

    (not (.allowPublicKeyRetrieval conf))
    (throw (SQLException. (str "RSA public key is not available client side (option serverRsaPublicKeyFile not set,"
                               " and allowPublicKeyRetrieval is off)")
                          "S1009"))

    :else
    (do
      ;; 1 asks for the public key. In `caching_sha2_password` it is 2.
      (send-bytes! out context (byte-array [1]))
      (let [packet (.readReusablePacket in)]
        (if (contains? #{0xFF 0xFE} (.getUnsignedByte packet))
          packet
          (do
            ;; the key follows a header byte
            (.skip packet)
            (let [key-bytes (byte-array (.readableBytes packet))]
              (.readBytes packet key-bytes)
              (send-encrypted-password! out context (CachingSha2PasswordPlugin/generatePublicKey key-bytes) password
                                        seed)
              (.readReusablePacket in))))))))

(defn -type
  "The name the server gives this authentication method."
  [_this]
  "sha256_password")

(defn -requireSecure
  "False, since without TLS the password is encrypted with the server's public key."
  [_this]
  false)

(defn -initialize
  "A plugin that logs in once with `password`."
  [_this password seed conf _host-address]
  (reify AuthenticationPlugin
    (process [_ out in context _ssl-fingerprint-validation?]
      (authenticate! password seed conf out in context))))
