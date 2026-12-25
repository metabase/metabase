(ns metabase.sso.core
  (:require
   [metabase.sso.common]
   [metabase.sso.google]
   [metabase.sso.ldap]
   [metabase.sso.ldap.default-implementation]
   [metabase.sso.ldap.settings]
   [metabase.sso.oidc.check]
   [metabase.sso.oidc.state]
   [metabase.sso.settings]
   [metabase.sso.slack-connect]
   [potemkin :as p]))

(p/import-vars
 [metabase.sso.common
  forced-reset-emails-link?
  ldap-directory-user
  sso-only-user?
  sso-source-only?
  sync-group-memberships!]
 [metabase.sso.ldap
  find-user
  verify-password]
 [metabase.sso.ldap.default-implementation
  LDAPSettings
  ldap-search-result->user-info]
 [metabase.sso.oidc.check
  check-oidc-configuration]
 [metabase.sso.oidc.state
  wrap-oidc-redirect
  clear-oidc-state-cookie
  site-redirect-url
  valid-redirect-url?
  validate-redirect-url!]
 [metabase.sso.settings
  google-auth-client-id
  google-auth-enabled
  send-new-sso-user-admin-email?
  sso-enabled?
  sso-source-enabled?]
 [metabase.sso.slack-connect
  disconnect-slack-account!
  slack-account-status
  slack-connect-identity-active?]
 [metabase.sso.ldap.settings
  ldap-enabled])

(p/import-def metabase.sso.ldap.default-implementation/UserInfo LDAPUserInfo)

(p/import-def metabase.sso.ldap.default-implementation/search ldap-search)
