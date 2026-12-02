(ns metabase.session.test-util
  "Helpers for tests that start a permission preview from a login session of an admin."
  (:require
   [metabase.initialization-status.core :as init-status]
   [metabase.session.core :as session]
   [metabase.test :as mt]
   [metabase.test.http-client :as client]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn insert-session!
  "Insert a login session of the user `user-id`, with `extra-columns` when given, and return its key. The caller wraps
  the test in `mt/with-model-cleanup [:model/Session]`."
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

(defn do-with-preview!
  "Call `f` with a live preview of rasta, started by crowberto from a new login session of his, and end the session
  afterwards. `f` gets the preview as [[session/start-preview!]] returns it, with the session's key as
  `:admin-session-key`. A preview needs the advanced permissions feature, which only a build with the enterprise code
  has: a test that needs the preview to be found calls this only when `config/ee-available?`."
  [f]
  (mt/with-premium-features #{:advanced-permissions}
    (init-status/set-complete!)
    (let [admin-session-key (insert-session! (mt/user->id :crowberto))
          preview           (assoc (start-preview! admin-session-key (mt/user->id :crowberto) (mt/user->id :rasta))
                                   :admin-session-key admin-session-key)]
      (try
        (f preview)
        (finally
          (t2/delete! :model/Session :key_hashed (session/hash-session-key admin-session-key)))))))

(defn start-preview-through-endpoint!
  "Start a preview as the user `user-id` through `POST /api/ee/permission_debug/preview/session`, from the login session
  with `admin-session-key`, expecting a 200, and return the response."
  [admin-session-key user-id]
  (client/client admin-session-key :post 200 "ee/permission_debug/preview/session" {:user_id user-id}))

(defn as-preview
  "Call `endpoint` with the preview `token` and no other credential, expecting `status`."
  [token method status endpoint & args]
  (apply client/client method status endpoint {:request-options {:headers {"x-metabase-preview-token" token}}} args))
