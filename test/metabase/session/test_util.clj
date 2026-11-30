(ns metabase.session.test-util
  "Helpers for tests that start a permission preview from a login session of an admin."
  (:require
   [metabase.session.core :as session]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn insert-session!
  "Insert a login session of the user `user-id`, with `extra-columns` when given, and return its key."
  ([user-id]
   (insert-session! user-id nil))
  ([user-id extra-columns]
   (let [session-key (session/generate-session-key)]
     (t2/insert! :model/Session (merge {:id         (session/generate-session-id)
                                        :key_hashed (session/hash-session-key session-key)
                                        :user_id    user-id}
                                       extra-columns))
     session-key)))

(defn start-preview!
  "Start a preview as the user `user-id` for the admin `admin-id` from the login session with `admin-session-key`, and
  return it."
  [admin-session-key admin-id user-id]
  (session/start-preview! {:user-id                user-id
                           :admin-user-id          admin-id
                           :admin-session-key-hash (session/hash-session-key admin-session-key)}))
