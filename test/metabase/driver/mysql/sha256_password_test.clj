(ns metabase.driver.mysql.sha256-password-test
  "The client only finds the plugin in an uberjar, so these tests call it directly.
  The e2e tests of a MySQL connection run in an uberjar."
  (:require
   [clojure.test :refer :all]
   [metabase.driver.mysql.sha256-password :as sha256-password]
   [metabase.test :as mt])
  (:import
   (java.io ByteArrayInputStream ByteArrayOutputStream)
   (java.security KeyPair KeyPairGenerator)
   (java.sql SQLException)
   (java.util Base64)
   (javax.crypto Cipher)
   (org.mariadb.jdbc Configuration)
   (org.mariadb.jdbc.client Context)
   (org.mariadb.jdbc.client.socket Reader Writer)
   (org.mariadb.jdbc.client.util MutableByte)
   (org.mariadb.jdbc.plugin AuthenticationPlugin)))

(set! *warn-on-reflection* true)

(def ^:private ok-packet (byte-array [0 0 0 2 0 0 0]))
(def ^:private error-packet (byte-array [0xFF 0x15 0x04]))

;; 20 bytes, then the null byte that ends it
(def ^:private seed (byte-array (concat (range 1 21) [0])))

(def ^:private key-pair
  (delay (.generateKeyPair (doto (KeyPairGenerator/getInstance "RSA") (.initialize 2048)))))

(defn- public-key-pem ^String []
  (str "-----BEGIN PUBLIC KEY-----\n"
       (.encodeToString (Base64/getMimeEncoder) (.getEncoded (.getPublic ^KeyPair @key-pair)))
       "\n-----END PUBLIC KEY-----\n"))

(defn- decrypt-password
  "The null-terminated password in `encrypted`, as the server reads it."
  [^bytes encrypted]
  (let [cipher (doto (Cipher/getInstance "RSA/ECB/OAEPWithSHA-1AndMGF1Padding")
                 (.init Cipher/DECRYPT_MODE (.getPrivate ^KeyPair @key-pair)))]
    (String. (byte-array (map bit-xor (.doFinal cipher encrypted) (cycle (butlast seed)))) "UTF-8")))

(defn- frame
  "`payload` as a packet: 3 bytes of length, a sequence number, then the payload."
  [payload]
  (let [n (count payload)]
    (concat [(bit-and n 0xFF) (bit-shift-right n 8) 0 0] payload)))

(defn- payloads
  "The payloads of the packets in `bs`."
  [bs]
  (when (seq bs)
    (let [[low high] (map #(bit-and % 0xFF) bs)
          [payload more] (split-at (+ low (* 256 high)) (drop 4 bs))]
      (cons (vec payload) (payloads more)))))

(defn- log-in
  "Log in to a server that sends `packets`. Returns the packets it was sent, and the first byte of the plugin's result."
  [{:keys [^String password options tls? packets]}]
  (let [conf    (Configuration/parse (str "jdbc:mariadb://localhost/?" options))
        sent    (ByteArrayOutputStream.)
        out     (Writer. sent (int 0) nil (MutableByte.) (MutableByte.))
        in      (Reader. (ByteArrayInputStream. (byte-array (mapcat frame packets))) conf (MutableByte.))
        context (reify Context
                  (hasClientCapability [_ _flag] (boolean tls?)))
        plugin  ^AuthenticationPlugin (sha256-password/-initialize nil password seed conf nil)
        result  (.process plugin out in context false)]
    {:sent   (payloads (.toByteArray sent))
     :result (.getUnsignedByte result)}))

(deftest ^:parallel password-over-tls-test
  (testing "TLS already encrypts the password, so it is sent as null-terminated text"
    (is (= {:sent [(vec (.getBytes "pässword\u0000" "UTF-8"))], :result 0}
           (log-in {:password "pässword", :tls? true, :packets [ok-packet]})))))

(deftest ^:parallel empty-password-test
  (doseq [password [nil ""]]
    (is (= {:sent [[]], :result 0}
           (log-in {:password password, :packets [ok-packet]})))))

(deftest ^:parallel password-without-tls-test
  (testing "with the key from the server"
    (let [key-packet      (byte-array (cons 1 (.getBytes (public-key-pem) "US-ASCII")))
          {:keys [sent result]} (log-in {:password "pässword"
                                         :options  "allowPublicKeyRetrieval=true"
                                         :packets  [key-packet ok-packet]})]
      (is (= [1] (first sent)))
      (is (= "pässword\u0000" (decrypt-password (byte-array (second sent)))))
      (is (= 2 (count sent)))
      (is (= 0 result))))
  (testing "the server's refusal to send its key is returned, and the password is not sent"
    (is (= {:sent [[1]], :result 0xFF}
           (log-in {:password "secret", :options "allowPublicKeyRetrieval=true", :packets [error-packet]}))))
  (testing "the password is not sent when the key may not be retrieved"
    (is (thrown-with-msg? SQLException #"allowPublicKeyRetrieval"
                          (log-in {:password "secret", :packets []})))))

(deftest ^:parallel configured-public-key-test
  (testing "a configured key is used even when the server's key may be retrieved"
    (mt/with-temp-file [path "sha256-public-key.pem"]
      (spit path (public-key-pem))
      (doseq [[description path-or-key] {"a file" path, "the key itself" (public-key-pem)}
              retrieval?                [true false]]
        (testing (str description ", allowPublicKeyRetrieval=" retrieval?)
          (let [options (str "allowPublicKeyRetrieval=" retrieval?
                             "&serverRsaPublicKeyFile=" path-or-key)
                {:keys [sent result]} (log-in {:password "secret", :options options, :packets [ok-packet]})]
            (is (= 1 (count sent)))
            (is (= "secret\u0000" (decrypt-password (byte-array (first sent)))))
            (is (= 0 result))))))))

(deftest ^:parallel wrong-password-test
  (testing "the server's error is returned for the client to throw"
    (is (= 0xFF
           (:result (log-in {:password "wrong", :tls? true, :packets [error-packet]}))))))
