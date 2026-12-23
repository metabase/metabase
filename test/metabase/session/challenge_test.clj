(ns metabase.session.challenge-test
  "Tests for the MFA login token (JWT sign/verify, and the proof that it was verified)."
  (:require
   [clojure.test :refer :all]
   [metabase.session.challenge :as session.challenge]
   [metabase.session.db :as session.db]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(defn- expired? [f]
  (try (f) false
       (catch ExceptionInfo e (= 401 (:status-code (ex-data e))))))

(deftest round-trip-test
  (let [user-id (mt/user->id :rasta)
        jwt     (session.challenge/issue-challenge-token user-id :provider/password)]
    (testing "a signed token verifies and returns the expected claims"
      (is (=? {::session.challenge/user-id  user-id
               ::session.challenge/provider "password"
               ::session.challenge/purpose  "mfa-challenge"
               ::session.challenge/jti      string?}
              (session.challenge/verify-token jwt "mfa-challenge"))))
    (testing "a tampered, garbage or empty token is a 401"
      (doseq [bad [(str jwt "tampered") "not-a-jwt" "" "a.b.c" "%%.%%.%%"]]
        (is (expired? #(session.challenge/verify-token bad "mfa-challenge")))))
    (testing "a token for one purpose is a 401 for the other"
      (is (expired? #(session.challenge/verify-token jwt "mfa-enrollment"))))))

(deftest inactive-user-test
  (mt/with-temp [:model/User {user-id :id} {:is_active false}]
    (is (expired? #(session.challenge/verify-token (session.challenge/issue-challenge-token user-id :provider/password)
                                                   "mfa-challenge")))))

(deftest app-db-outage-is-not-an-expired-token-test
  (let [jwt (session.challenge/issue-challenge-token (mt/user->id :rasta) :provider/password)]
    (mt/with-dynamic-fn-redefs [session.db/user-login-status (fn [_] (throw (ex-info "app DB down" {})))]
      (is (thrown-with-msg? ExceptionInfo #"app DB down"
                            (session.challenge/verify-token jwt "mfa-challenge"))))))

(deftest check-token-test
  (let [jwt   (session.challenge/issue-challenge-token (mt/user->id :rasta) :provider/password)
        token (session.challenge/verify-token jwt "mfa-challenge")]
    (is (= token (session.challenge/check-token token "mfa-challenge")))
    (testing "a token for the other purpose, or a plain map of the same claims, is refused"
      (is (thrown? ExceptionInfo (session.challenge/check-token token "mfa-enrollment")))
      (is (thrown? ExceptionInfo (session.challenge/check-token (into {} token) "mfa-challenge"))))
    (testing "the claims cannot be changed after they were signed"
      (is (thrown? ExceptionInfo (assoc token ::session.challenge/user-id (mt/user->id :crowberto)))))))
