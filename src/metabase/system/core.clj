(ns metabase.system.core
  (:require
   [metabase.system.paths]
   [metabase.system.settings]
   [potemkin :as p]))

(comment metabase.system.paths/keep-me
         metabase.system.settings/keep-me)

(p/import-vars
 [metabase.system.paths
  ensure-readable-path!
  ensure-writable-path!
  every-path-readable?
  every-path-writable?
  readable-path?
  writable-path?]
 [metabase.system.settings
  admin-email
  admin-email!
  available-fonts
  available-locales
  available-timezones
  site-locale
  site-locale!
  site-path
  site-url
  site-url!
  site-uuid
  startup-time-millis
  startup-time-millis!])
