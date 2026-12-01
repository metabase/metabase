(ns metabase.embedding.jwt-test
  (:require
   [buddy.sign.jwt :as jwt]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.embedding.jwt :as embed]
   [metabase.test :as mt]
   [metabase.tiles.api-test :as tiles.api-test]
   [metabase.util.json :as json]
   [metabase.util.random :as u.random])
  (:import
   (java.util Base64)))

(set! *warn-on-reflection* true)

(def ^:private ^String token-with-alg-none
  "eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJhZG1pbiI6dHJ1ZX0.3Dbtd6Z0yuSfw62fOzBGHyiL0BJp3pod_PZE-BBdR-I")

(deftest ^:parallel validate-token-test
  (testing "check that are token is in fact valid"
    (is (= {:admin true}
           (jwt/unsign token-with-alg-none "")))))

(deftest disallow-unsigned-tokens-test
  (testing "check that we disallow tokens signed with alg = none"
    (mt/with-temporary-setting-values [embedding-secret-key (u.random/secure-hex 32)]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"JWT `alg` cannot be `none`"
           (embed/unsign token-with-alg-none))))))

(defn unsecured-token [claims]
  (let [encode #(.encodeToString (.withoutPadding (Base64/getUrlEncoder)) (.getBytes ^String (json/encode %) "UTF-8"))]
    (str (encode {:alg "none"}) "." (encode claims) ".")))

(deftest unsign-refuses-preview-token-for-superuser-test
  (mt/with-test-user :crowberto
    (let [token (unsecured-token {:resource {:question 1} :params {}})]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"JWT `alg` cannot be `none`"
                            (embed/unsign token))))))

(deftest preview-decoding-test
  (mt/with-test-user :crowberto
    (let [claims {:resource {:dashboard 1} :params {} :_embedding_params {}}
          token (unsecured-token claims)]
      (is (= claims (embed/unsign-for-preview token)))
      (testing "Preview ignores token timestamps"
        (doseq [timestamps [{:exp 1}
                            {:nbf 4102444800}
                            {:exp "later" :iat "now" :nbf "later"}]
                :let [claims (merge claims timestamps)]]
          (is (= claims (embed/unsign-for-preview (unsecured-token claims))))))
      (doseq [invalid [(str token "signature")
                       (jwt/sign claims (u.random/secure-hex 32))]]
        (is (thrown? clojure.lang.ExceptionInfo (embed/unsign-for-preview invalid)))))))

(deftest embedding-secret-is-hidden-test
  (let [secret (apply str (repeat 64 "a"))]
    (mt/with-temporary-setting-values [embedding-secret-key secret]
      (let [settings (mt/user-http-request :crowberto :get 200 "setting")
            properties (mt/user-http-request :crowberto :get 200 "session/properties")]
        (is (= "**********aa" (:value (some #(when (= "embedding-secret-key" (:key %)) %) settings))))
        (is (not (contains? properties :embedding-secret-key)))))))

(deftest public-call-paths-refuse-preview-test
  (mt/with-temporary-setting-values [embedding-secret-key (u.random/secure-hex 32)
                                     enable-embedding-modular true]
    (let [claims {:resource {:dashboard 1 :question 1} :params {} :_embedding_params {}}]
      (doseq [token [(unsecured-token claims) (jwt/sign claims (u.random/secure-hex 32))]
              path [(str "embed/card/" token)
                    (str "embed/card/" token "/query")
                    (str "embed/card/" token "/query/csv")
                    (str "embed/card/" token "/params/p/values")
                    (str "embed/card/" token "/params/p/search/a")
                    (str "embed/card/" token "/params/p/remapping")
                    (str "embed/dashboard/" token "/dashcard/1/card/1")
                    (str "embed/dashboard/" token "/dashcard/1/card/1/csv")
                    (str "embed/pivot/card/" token "/query")
                    (str "embed/pivot/dashboard/" token "/dashcard/1/card/1")
                    (str "embed/tiles/card/" token "/1/1/1")
                    (str "embed/tiles/dashboard/" token "/dashcard/1/card/1/1/1/1")
                    (str "embed/dashboard/" token)
                    (str "embed/dashboard/" token "/params/p/values")
                    (str "embed/dashboard/" token "/params/p/search/a")
                    (str "embed/dashboard/" token "/params/p/remapping")]]
        (is (string? (mt/user-http-request :crowberto :get 400 path :value "a"
                                           :latField (tiles.api-test/encoded-lat-field-ref)
                                           :lonField (tiles.api-test/encoded-lon-field-ref))))))))

(deftest preview-base64url-test
  (mt/with-test-user :crowberto
    (let [claims {:resource {:question 1}
                  :params {"text" ">>>??? Zürich ✓"}
                  :_embedding_params {"text" "enabled"}}
          token (unsecured-token claims)]
      (is (str/includes? token "-"))
      (is (str/includes? token "_"))
      (is (not (str/includes? token "=")))
      (is (= claims (embed/unsign-for-preview token))))))

(deftest preview-direct-authorization-test
  (let [token (unsecured-token {:resource {:question 1} :params {} :_embedding_params {}})]
    (doseq [user [nil :rasta]
            message [token "invalid.token." nil]]
      (mt/with-test-user user
        (is (= 403 (try
                     (embed/unsign-for-preview message)
                     :allowed
                     (catch clojure.lang.ExceptionInfo e
                       (:status-code (ex-data e))))))))))
