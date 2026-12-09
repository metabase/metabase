(ns metabase.driver.sql-jdbc.connection.ssh-tunnel-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.sql-jdbc.connection.ssh-tunnel :as ssh]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.log :as log])
  (:import
   (java.io BufferedReader InputStreamReader PrintWriter)
   (java.net InetSocketAddress ServerSocket Socket)
   (java.security KeyPair PublicKey)
   (org.apache.sshd.client.session ClientSession)
   (org.apache.sshd.common.cipher BuiltinCiphers)
   (org.apache.sshd.common.compression BuiltinCompressions)
   (org.apache.sshd.common.config.keys PublicKeyEntry)
   (org.apache.sshd.common.kex BuiltinDHFactories KexProposalOption)
   (org.apache.sshd.common.keyprovider KeyPairProvider)
   (org.apache.sshd.server ServerBuilder SshServer)
   (org.apache.sshd.server.auth.password PasswordAuthenticator)
   (org.apache.sshd.server.forward AcceptAllForwardingFilter)))

(set! *warn-on-reflection* true)

(def ssh-username "jsmith")
(def ssh-password "supersecret")
(def ssh-mock-server-with-password-port "mock port" 12221)
(def ^:private ssh-publickey "test_resources/ssh/ssh_test.pub")
(def ^:private ssh-key "test_resources/ssh/ssh_test")
(def ^:private ssh-key-invalid "test_resources/ssh/ssh_test_invalid")
(def ^:private ssh-publickey-passphrase "test_resources/ssh/ssh_test_passphrase.pub")
(def ^:private ssh-key-with-passphrase "test_resources/ssh/ssh_test_passphrase")
(def ^:private ssh-key-passphrase "Password1234")
(def ^:private ssh-mock-server-with-publickey-port 12222)   ; ED25519 pubkey
(def ^:private ssh-mock-server-with-publickey-passphrase-port 12223) ; RSA pubkey

;;--------------
;; mock ssh server fixtures
;;--------------

(defn- start-ssh-mock-server-with-password!
  "start a ssh mock server with password auth challenge"
  ^SshServer [port]
  (try
    (let [password-auth    (reify org.apache.sshd.server.auth.password.PasswordAuthenticator
                             (authenticate [_ username password _session]
                               (and
                                (= username ssh-username)
                                (= password ssh-password))))
          keypair-provider (org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider.)
          sshd             (doto (SshServer/setUpDefaultServer)
                             (.setHost "127.0.0.1")
                             (.setPort port)
                             (.setKeyPairProvider keypair-provider)
                             (.setPasswordAuthenticator password-auth)
                             (.setForwardingFilter AcceptAllForwardingFilter/INSTANCE)
                             .start)]
      (log/debug "ssh mock server (with password) started")
      sshd)
    (catch Throwable e
      (throw (ex-info (format "Error starting SSH mock server with password on port %d" port)
                      {:port port}
                      e)))))

(defn- start-ssh-mock-server-with-public-key!
  "start a ssh mock server with public key auth challenge"
  [pubkey port]
  (try
    (let [keypair-provider (new org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider)
          publickey-file   (io/file pubkey)
          publickey-auth   (org.apache.sshd.server.config.keys.AuthorizedKeysAuthenticator. (.toPath publickey-file))
          sshd             (doto (SshServer/setUpDefaultServer)
                             (.setPort port)
                             (.setKeyPairProvider keypair-provider)
                             (.setPublickeyAuthenticator publickey-auth)
                             (.setForwardingFilter AcceptAllForwardingFilter/INSTANCE)
                             .start)]
      (log/debug "ssh mock server (with publickey) started")
      sshd)
    (catch Throwable e
      (throw (ex-info (format "Error starting SSH mock server with public key on port %d" port)
                      {:port port}
                      e)))))

(defonce ^:private servers* (atom nil))

(defn stop-mock-servers!
  "Stops mock ssh servers"
  []
  (doseq [^SshServer server @servers*]
    (try
      (log/debugf "Stop mock server %s" server)
      (.stop server)
      (catch Exception e
        (log/error e "Error stopping mock server"))))
  (reset! servers* nil))

(defn start-mock-servers!
  "Starts mock ssh servers"
  []
  (try
    (doseq [start-server! [#(start-ssh-mock-server-with-password! ssh-mock-server-with-password-port)
                           #(start-ssh-mock-server-with-public-key!
                             ssh-publickey ssh-mock-server-with-publickey-port)
                           #(start-ssh-mock-server-with-public-key!
                             ssh-publickey-passphrase ssh-mock-server-with-publickey-passphrase-port)]]
      (let [server (start-server!)]
        (log/debugf "Started mock server %s" server)
        (swap! servers* conj server)))
    (catch Throwable e
      (log/error e "Error starting servers")
      (throw (ex-info "Error starting mock server" {} e)))))

(defn do-with-mock-servers
  "Fixture to start and stop mock ssh servers."
  [thunk]
  (try
    (stop-mock-servers!)
    (start-mock-servers!)
    (thunk)
    (finally
      (stop-mock-servers!))))

(use-fixtures :once do-with-mock-servers)

;;--------------
;; tests
;;--------------

;; correct password
(deftest connects-with-correct-password
  (#'ssh/start-ssh-tunnel!
   {:tunnel-user ssh-username
    :tunnel-host "127.0.0.1"
    :tunnel-port ssh-mock-server-with-password-port
    :tunnel-pass ssh-password
    :host        "127.0.0.1"
    :port        1234}))

;; incorrect password
(deftest throws-exception-on-incorrect-password
  (is (thrown?
       org.apache.sshd.common.SshException
       (#'ssh/start-ssh-tunnel!
        {:tunnel-user ssh-username
         :tunnel-host "127.0.0.1"
         :tunnel-port ssh-mock-server-with-password-port
         :tunnel-pass (str ssh-password "invalid")
         :host        "127.0.0.1"
         :port        1234}))))

;; correct ssh key
(deftest connects-with-correct-ssh-key
  (is (some?
       (#'ssh/start-ssh-tunnel!
        {:tunnel-user        ssh-username
         :tunnel-host        "127.0.0.1"
         :tunnel-port        ssh-mock-server-with-publickey-port
         :tunnel-private-key (slurp ssh-key)
         :host               "127.0.0.1"
         :port               1234}))))

;; incorrect ssh key
(deftest throws-exception-on-incorrect-ssh-key
  (is (thrown?
       org.apache.sshd.common.SshException
       (#'ssh/start-ssh-tunnel!
        {:tunnel-user        ssh-username
         :tunnel-host        "127.0.0.1"
         :tunnel-port        ssh-mock-server-with-publickey-port
         :tunnel-private-key (slurp ssh-key-invalid)
         :host               "127.0.0.1"
         :port               1234}))))

;; correct ssh key
(deftest connects-with-correct-ssh-key-and-passphrase
  (is (some?
       (#'ssh/start-ssh-tunnel!
        {:tunnel-user                   ssh-username
         :tunnel-host                   "127.0.0.1"
         :tunnel-port                   ssh-mock-server-with-publickey-passphrase-port
         :tunnel-private-key            (slurp ssh-key-with-passphrase)
         :tunnel-private-key-passphrase ssh-key-passphrase
         :host                          "127.0.0.1"
         :port                          1234}))))

(deftest throws-exception-on-incorrect-ssh-key-and-passphrase
  (is (thrown?
       java.io.StreamCorruptedException
       (#'ssh/start-ssh-tunnel!
        {:tunnel-user                   ssh-username
         :tunnel-host                   "127.0.0.1"
         :tunnel-port                   ssh-mock-server-with-publickey-passphrase-port
         :tunnel-private-key            (slurp ssh-key-with-passphrase)
         :tunnel-private-key-passphrase "this-is-the-wrong-passphrase"
         :host                          "127.0.0.1"
         :port                          1234}))))

(deftest connects-with-default-tunnel-port-test
  (with-redefs [ssh/default-ssh-tunnel-port ssh-mock-server-with-password-port]
    (#'ssh/start-ssh-tunnel!
     {:tunnel-user ssh-username
      :tunnel-host "127.0.0.1"
      :tunnel-pass ssh-password
      :host        "127.0.0.1"
      :port        1234})))

(deftest ssh-tunnel-works
  (testing "ssh tunnel can properly tunnel"
    (with-open [server (doto (ServerSocket. 0) ; 0 -- let ServerSocket pick a random port
                         (.setSoTimeout 10000))
                socket (Socket.)]
      (let [port          (.getLocalPort server)
            server-thread (future (with-open [client-socket (.accept server)
                                              out-server    (PrintWriter. (.getOutputStream client-socket) true)]
                                    (.println out-server "hello from the ssh tunnel")))]
        ;; this will try to open a TCP connection via the tunnel.
        (ssh/with-ssh-tunnel [details-with-tunnel {:tunnel-enabled                true
                                                   :tunnel-user                   ssh-username
                                                   :tunnel-host                   "127.0.0.1"
                                                   :tunnel-port                   ssh-mock-server-with-publickey-passphrase-port
                                                   :tunnel-private-key            (slurp ssh-key-with-passphrase)
                                                   :tunnel-private-key-passphrase ssh-key-passphrase
                                                   :host                          "127.0.0.1"
                                                   :port                          port}]
          (.connect socket (InetSocketAddress. "127.0.0.1" ^Integer (:tunnel-entrance-port details-with-tunnel)) 3000)
          ;; cause our future to run to completion
          (u/deref-with-timeout server-thread 12000)
          (with-open [in-client (BufferedReader. (InputStreamReader. (.getInputStream socket)))]
            (is (= "hello from the ssh tunnel" (.readLine in-client)))))))))

;;--------------
;; host key verification tests
;;--------------

(defn- server-known-hosts-line
  "Extract the server's host key and format it as a known_hosts line for the given host and port."
  ^String [^SshServer server ^String host ^Integer port]
  (let [^KeyPairProvider kpp (.getKeyPairProvider server)
        ^KeyPair kp          (first (.loadKeys kpp nil))
        ^PublicKey pub       (.getPublic kp)
        key-str              (PublicKeyEntry/toString pub)]
    (format "[%s]:%d %s" host port key-str)))

(defn- get-server-by-port
  "Find a running mock server by its port."
  ^SshServer [port]
  (some (fn [^SshServer s] (when (= (.getPort s) port) s)) @servers*))

(defn- negotiated-algorithms [details]
  (ssh/with-ssh-tunnel [tunnel details]
    (let [^ClientSession session (:tunnel-session tunnel)]
      (mapv #(.getNegotiatedKexParameter session %)
            [KexProposalOption/ALGORITHMS KexProposalOption/C2SENC KexProposalOption/S2CENC]))))

(deftest ssh-tunnel-encryption-test
  (with-open [server (start-ssh-mock-server-with-password! 0)]
    (let [port       (.getPort server)
          details    {:tunnel-enabled true
                      :tunnel-host    "127.0.0.1"
                      :tunnel-port    port
                      :tunnel-user    ssh-username
                      :tunnel-pass    ssh-password
                      :host           "127.0.0.1"
                      :port           1234}
          strict     (assoc details :tunnel-require-mlkem-aes256 true)
          known-host (server-known-hosts-line server "127.0.0.1" port)
          auth-calls (atom 0)
          auth       (.getPasswordAuthenticator server)
          offer      (fn [key-exchanges ciphers]
                       (.setKeyExchangeFactories server (mapv #(.apply ServerBuilder/DH2KEX %) key-exchanges))
                       (.setCipherFactories server ciphers))]
      (.setPasswordAuthenticator server (reify PasswordAuthenticator
                                          (authenticate [_ user password session]
                                            (swap! auth-calls inc)
                                            (.authenticate auth user password session))))
      (testing "The default prefers ML-KEM even when the server lists it last"
        (offer [BuiltinDHFactories/curve25519 BuiltinDHFactories/sntrup761x25519 BuiltinDHFactories/mlkem768x25519]
               [BuiltinCiphers/aes128gcm])
        (is (= ["mlkem768x25519-sha256" "aes128-gcm@openssh.com" "aes128-gcm@openssh.com"]
               (negotiated-algorithms details))))
      (testing "The checkbox accepts all three ML-KEM hybrids and requires AES-256-GCM in both directions"
        (doseq [^BuiltinDHFactories kex [BuiltinDHFactories/mlkem768x25519
                                         BuiltinDHFactories/mlkem768nistp256
                                         BuiltinDHFactories/mlkem1024nistp384]]
          (offer [kex] [BuiltinCiphers/aes128gcm BuiltinCiphers/aes256gcm])
          (is (= [(.getName kex) "aes256-gcm@openssh.com" "aes256-gcm@openssh.com"]
                 (negotiated-algorithms strict)))))
      (testing "Servers offering other algorithms can connect only when the checkbox is off"
        (doseq [[^BuiltinDHFactories kex ^BuiltinCiphers cipher error]
                [[BuiltinDHFactories/curve25519        BuiltinCiphers/aes256gcm #"No shared SSH key exchange"]
                 [BuiltinDHFactories/sntrup761x25519   BuiltinCiphers/aes256gcm #"No shared SSH key exchange"]
                 [BuiltinDHFactories/mlkem768x25519    BuiltinCiphers/aes128gcm #"No shared SSH cipher"]
                 [BuiltinDHFactories/mlkem1024nistp384 BuiltinCiphers/aes256ctr #"No shared SSH cipher"]]]
          (offer [kex] [cipher])
          (let [before @auth-calls]
            (is (thrown-with-msg? Exception error (negotiated-algorithms strict)))
            (is (= before @auth-calls) "The client must disconnect before sending credentials")
            (is (= [(.getName kex) (.getName cipher) (.getName cipher)] (negotiated-algorithms details)))
            (is (< before @auth-calls)))))
      (testing "A compression mismatch with matching key exchange and cipher gets a general error"
        (offer [BuiltinDHFactories/mlkem768x25519] [BuiltinCiphers/aes256gcm])
        (let [compression (.getCompressionFactories server)]
          (try
            (.setCompressionFactories server [BuiltinCompressions/zlib])
            (is (= ["SSH negotiation failed. Check the SSH server logs for details."]
                   (try (negotiated-algorithms strict)
                        (catch Exception e (u/all-ex-messages e)))))
            (finally
              (.setCompressionFactories server compression)))))
      (testing "The checkbox preserves known_hosts verification"
        (offer [BuiltinDHFactories/mlkem768x25519] [BuiltinCiphers/aes256gcm])
        (is (= "mlkem768x25519-sha256" (first (negotiated-algorithms (assoc strict :tunnel-known-hosts known-host)))))
        (let [wrong-host-key (format "[127.0.0.1]:%d %s" port (slurp ssh-publickey))]
          (is (thrown-with-msg? Exception #"(?i)(server key|key.*verif)"
                                (negotiated-algorithms (assoc strict :tunnel-known-hosts wrong-host-key)))))))))

(deftest secondary-ssh-tunnels-honor-primary-requirement-test
  (mt/when-ee-evailable
   (mt/with-premium-features #{:writable-connection :workspaces}
     (with-open [server (start-ssh-mock-server-with-password! 0)]
       (.setKeyExchangeFactories server [(.apply ServerBuilder/DH2KEX BuiltinDHFactories/curve25519)])
       (let [details   {:tunnel-enabled true :tunnel-host "127.0.0.1" :tunnel-port (.getPort server)
                        :tunnel-user ssh-username :tunnel-pass ssh-password :host "127.0.0.1" :port 1234}
             unchecked {:tunnel-require-mlkem-aes256 false}
             database  {:lib/type :metadata/database :id 1
                        :details (assoc details :tunnel-require-mlkem-aes256 true)
                        :write-data-details unchecked :admin-details unchecked}]
         (is (= "curve25519-sha256" (first (negotiated-algorithms details))))
         (doseq [with-connection [driver.conn/do-with-write-connection
                                  driver.conn/do-with-transform-connection
                                  driver.conn/do-with-admin-connection]]
           (with-connection
             #(is (thrown-with-msg? Exception #"No shared SSH key exchange"
                                    (negotiated-algorithms (driver.conn/effective-details database)))))))))))

(deftest connects-with-correct-known-hosts
  (testing "SSH tunnel connects when known_hosts matches the server's host key"
    (let [server      (get-server-by-port ssh-mock-server-with-password-port)
          known-hosts (server-known-hosts-line server "127.0.0.1" ssh-mock-server-with-password-port)]
      (is (some?
           (#'ssh/start-ssh-tunnel!
            {:tunnel-user        ssh-username
             :tunnel-host        "127.0.0.1"
             :tunnel-port        ssh-mock-server-with-password-port
             :tunnel-pass        ssh-password
             :tunnel-known-hosts known-hosts
             :host               "127.0.0.1"
             :port               1234}))))))

(deftest rejects-mismatched-known-hosts
  (testing "SSH tunnel is rejected when known_hosts does not match the server's host key"
    (let [wrong-known-hosts (format "[127.0.0.1]:%d ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIIIuaEsaxnzVIkyMvjrCMJmavCqdHOoG7GCmGJ0Il5CW"
                                    ssh-mock-server-with-password-port)]
      (is (thrown?
           Exception
           (#'ssh/start-ssh-tunnel!
            {:tunnel-user        ssh-username
             :tunnel-host        "127.0.0.1"
             :tunnel-port        ssh-mock-server-with-password-port
             :tunnel-pass        ssh-password
             :tunnel-known-hosts wrong-known-hosts
             :host               "127.0.0.1"
             :port               1234}))))))
