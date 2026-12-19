---
title: "Authentication overview"
summary: Set up SSO and SCIM provisioning, set password, session, and two-factor rules, and create API keys.
redirect_from:
  - /docs/latest/administration-guide/sso
---

# Authentication overview

Metabase offers several options for authentication. To set up accounts and groups, see [People overview](../people-and-groups/start.md).

## SSO for Metabase Open Source and Starter plans

- [Google Sign-in](./google-sign-in.md)
- [LDAP](./ldap.md)

## SSO for Metabase Pro and Enterprise plans

With [Pro and Enterprise plans](https://www.metabase.com/pricing), you have more options to help orchestrate lots of people and groups.

- [JWT][jwt]
- LDAP advanced features
  - [Group membership filter](./ldap.md#group-membership-filter)
  - [Syncing user attributes](./ldap.md#syncing-user-attributes-with-ldap)
- [OIDC][oidc]
  - [Keycloak][oidc-keycloak]
- [SAML][saml]
  - [Auth0][saml-auth0]
  - [Microsoft Entra ID][azure-ad]
  - [Google][saml-google]
  - [Keycloak][saml-keycloak]
  - [Okta][saml-okta]

## [User provisioning](./user-provisioning.md)

Metabase supports user provisioning via the SCIM protocol.

## [Changing password complexity](./passwords.md)

Make people use longer and more complex passwords.

## [Changing session expiration](./session-expiration.md)

Tell Metabase how long it should wait before asking people to log in again.

## [Two-factor authentication](./two-factor-authentication.md)

Have people confirm their identity with an authenticator app when they log in.

## [API keys](./api-keys.md)

Create keys to authenticate API calls.

[oidc]: ./oidc.md
[oidc-keycloak]: ./oidc-keycloak.md
[azure-ad]: ./saml-azure.md
[jwt]: ./jwt.md
[saml-okta]: ./saml-okta.md
[saml]: ./saml.md
[saml-auth0]: ./saml-auth0.md
[saml-google]: ./saml-google.md
[saml-keycloak]: ./saml-keycloak.md
