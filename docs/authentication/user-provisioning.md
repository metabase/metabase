---
title: User provisioning with SCIM
summary: Use SCIM to create, update, and deactivate Metabase accounts automatically from your identity provider.
redirect_from:
  - /docs/latest/people-and-groups/user-provisioning
---

# User provisioning with SCIM

{% include plans-blockquote.html feature="User provisioning with SCIM" %}

Metabase supports user provisioning via the System for Cross-domain Identity Management (SCIM) protocol. In addition to Single Sign-on (SSO), you can set up user provisioning in Metabase with SCIM to:

- **Decouple authentication from provisioning**. Even though anyone could authenticate with SSO, you may only want some people to be able to create an account in Metabase.
- **Support deprovisioning user accounts**. If you deactivate someone from your SSO, SCIM can let Metabase know to deactivate their Metabase account as well.

> For now, Metabase officially supports SCIM for [Okta](https://help.okta.com/en-us/content/topics/apps/apps_app_integration_wizard_scim.htm?cshid=ext_Apps_App_Integration_Wizard-scim) and [Microsoft Entra ID](https://learn.microsoft.com/en-us/entra/identity/app-provisioning/configure-automatic-user-provisioning-portal). Other SCIM providers may work, but we haven't tested them. If you're having issues with another identity provider, please [reach out to us](https://www.metabase.com/help-premium).

## Set up user provisioning via SCIM

![Setting up user provisioning with SCIM in Metabase](https://cdn.metabase.com/docs/2a756c966cdf0f05ee32ef734d94c86a16c1e4fdbb1557de9b64e1fbb57b402b/user-provisioning.png)

To set up user provisioning:

1. Click the **grid** icon in the upper right and navigate to **Admin** > **Settings**> **Authentication**.

2. Click the **User provisioning** tab.
3. Toggle on user provisioning.

Metabase will tell you the SCIM endpoint URL and SCIM token to share with your identity provider.

On self-hosted Metabases, you can also turn SCIM user provisioning on or off with the [`MB_SCIM_ENABLED`](../configuring-metabase/environment-variables.md#mb_scim_enabled) environment variable.

> SAML user provisioning is always disabled when SCIM is enabled.

## SCIM endpoint URL

The SCIM endpoint is `/api/ee/scim/v2`. So your URL will look something like:

```
https://metabase.example.com/api/ee/scim/v2
```

Replacing the hostname with your Metabase's hostname.

Share this endpoint URL with your identity provider.

## SCIM token

Copy the token and save the token somewhere safe. For security, Metabase can't show you the token again. You can, however, regenerate the token, but you'll need to let your identity provider know about the new token.

## SCIM with Okta

Once you've enabled SCIM in Metabase and gotten your SCIM endpoint URL and SCIM token, follow the docs for [Setting up SCIM in Okta](https://help.okta.com/en-us/content/topics/apps/apps_app_integration_wizard_scim.htm?cshid=ext_Apps_App_Integration_Wizard-scim).

With Okta, Metabase supports user and group provisioning; groups are created and populated in Metabase. The authentication mode you need to set is "HTTP Header".

## SCIM with Microsoft Entra ID

Once you've enabled SCIM in Metabase and gotten your SCIM endpoint URL and SCIM token, follow the docs for [Setting up SCIM in Microsoft Entra ID](https://learn.microsoft.com/en-us/entra/identity/app-provisioning/configure-automatic-user-provisioning-portal).

With Microsoft Entra ID, Metabase only supports user provisioning (groups aren't created or populated).

## Further reading

- [Authenticating with SAML](./saml.md)
- [SAML with Okta](./saml-okta.md)
- [SAML with Microsoft Entra ID](./saml-azure.md)
- [OIDC-based authentication](./oidc.md)
