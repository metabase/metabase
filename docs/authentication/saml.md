---
title: SAML-based authentication
summary: Set up SAML single sign-on with your identity provider, including user provisioning and passing user attributes into Metabase permissions.
redirect_from:
  - /docs/latest/enterprise-guide/authenticating-with-saml
  - /docs/latest/people-and-groups/authenticating-with-saml
---

# SAML-based authentication

{% include plans-blockquote.html feature="SAML authentication" %}

Integrating your SSO with Metabase allows you to:

- Provision a Metabase account when someone logs in to Metabase.
- Automatically pass user attributes from your SSO to Metabase to power [row and column security](../permissions/row-and-column-security.md).
- Let people access Metabase without re-authenticating.

## Confirm the password for your Metabase admin account

Before setting up SAML, make sure you know the password for your Metabase admin account. If you encounter any issues during the setup process, you can login via the "Admin backup login" option on the sign-in screen.

## Setting up SAML with your IdP in Metabase

After you [confirm the password for your Metabase admin account](#confirm-the-password-for-your-metabase-admin-account), go to **Admin** > **Settings** > **Authentication**. In the **SAML** section, click **Set up**. You can also click **SAML** in the sidebar under **Authentication**.

The form includes the following sections:

1. [Identity provider (IdP) configuration](#identity-provider-idp-configuration)
2. [Identity provider info](#identity-provider-info)
3. [User provisioning](#user-provisioning)
4. [Sign SSO requests](#sign-sso-requests)
5. [Group mapping](#group-mapping)

## SAML guides

First you'll need to make sure things are configured correctly with your IdP. Each IdP handles SAML setup differently.

We've written up some guides for the most common providers:

- [Auth0](saml-auth0.md)
- [Microsoft Entra ID](saml-azure.md)
- [Google](saml-google.md)
- [Keycloak](saml-keycloak.md)
- [Okta](saml-okta.md)

If you don't see your IdP listed here:

- Refer to your IdP's reference docs on configuring SAML. You'll be looking for something like this [OneLogin SAML guide](https://onelogin.service-now.com/support?id=kb_article&sys_id=83f71bc3db1e9f0024c780c74b961970).
- Using the information found on the Metabase SAML form, fill out your IdP's SAML form.
- For more information, see the next section on [Identity provider (IdP) configuration](#identity-provider-idp-configuration).

## User provisioning

User provisioning is enabled by default. When someone logs in via SAML SSO, Metabase creates an account for them if they don't have one, and reactivates their account if it is deactivated. The switch saves on its own, so you don't need to click **Save and enable** after you change it.

If you disable user provisioning, users without accounts or with deactivated accounts will not be able to log in.

If you manage user provisioning with [SCIM](./user-provisioning.md), you can't turn on SAML user provisioning.

On self-hosted Metabases, you can also turn SAML user provisioning on or off with the [`MB_SAML_USER_PROVISIONING_ENABLED`](../configuring-metabase/environment-variables.md#mb_saml_user_provisioning_enabled) environment variable or, on Pro and Enterprise plans, in the [config file](../configuring-metabase/config-file.md).

## Identity provider (IdP) configuration

The top portion of the SAML form in Metabase has the information you'll need to fill out your IdP's SAML form, with buttons to make copying the information easy.

The names of the fields in the Metabase SAML form won't always match the names used by your IdP. We've provided a description of each field below to help you map information from one place to another.

### URL the IdP should redirect back to

The redirect URL is the web address that people will be sent to after signing in with your IdP. To redirect people to your Metabase, your redirect URL should be your Metabase [Site URL](../configuring-metabase/settings.md#site-url), with `/auth/sso` at the end.

For example, if your Metabase Site URL is `https://metabase.yourcompany.com`, you'll use

```
https://metabase.yourcompany.com/auth/sso
```

as the redirect URL in your IdP's SAML form.

Different IdPs use different names for the redirect URL. Here are some common examples:

| Provider               | Name                     |
| ---------------------- | ------------------------ |
| [Auth0](saml-auth0.md) | Application Callback URL |
| [Okta](saml-okta.md)   | Single Sign On URL       |
| OneLogin               | ACS (Consumer) URL       |

### SAML attributes

Metabase will automatically log in people who've been authenticated by your SAML identity provider. To do so, the first assertion returned in the identity provider's SAML response _must_ contain attributes for each person's first name, last name, and email.

Most IdPs already include these assertions by default, but some (such as [Okta](./saml-okta.md)) must be configured to include them.

Metabase shows the values for **User's email attribute**, **User's first name attribute**, and **User's last name attribute**. Copy each one into an input box labeled "Name" in your IdP's attribute statements section.

> If you allow people to edit their email addresses: make sure to update the corresponding account emails in Metabase. Keeping email addresses in sync will protect people from losing access to their accounts.

On self-hosted Metabases, you can also set these attribute names with the environment variables [`MB_SAML_ATTRIBUTE_EMAIL`](../configuring-metabase/environment-variables.md#mb_saml_attribute_email), [`MB_SAML_ATTRIBUTE_FIRSTNAME`](../configuring-metabase/environment-variables.md#mb_saml_attribute_firstname), and [`MB_SAML_ATTRIBUTE_LASTNAME`](../configuring-metabase/environment-variables.md#mb_saml_attribute_lastname), or, on Pro and Enterprise plans, in the [config file](../configuring-metabase/config-file.md).

## Identity provider info

Metabase will now need to know some things about your IdP. Here's a breakdown of each of the settings:

### SAML identity provider URL

Metabase will redirect login requests to the Identity Provider URL, where people will go to log in with SSO. The URL must be an absolute URL that starts with `https://`.

Different IdPs use different names for the Identity Provider URL. Here are some common examples:

| Provider               | Name                                 |
| ---------------------- | ------------------------------------ |
| [Auth0](saml-auth0.md) | Identity Provider Login URL          |
| [Okta](saml-okta.md)   | Identity Provider Single-Sign On URL |
| OneLogin               | SAML 2.0 Endpoint (HTTP)             |

On self-hosted Metabases, you can also set the identity provider URL with the [`MB_SAML_IDENTITY_PROVIDER_URI`](../configuring-metabase/environment-variables.md#mb_saml_identity_provider_uri) environment variable or, on Pro and Enterprise plans, in the [config file](../configuring-metabase/config-file.md).

### SAML identity provider certificate

The SAML identity provider certificate is an encoded certificate that Metabase will use when connecting to the IdP URI. The certificate will look like a big blob of text that you'll want to copy and paste carefully — the spacing is important!

Your IdP might have you download this certificate as a file (usually `.cer` or `.pem`), which you'll then need to open up in a text editor to copy the contents to then paste into the box in Metabase.

Note that your certificate text may include header and footer comments that look like `-----BEGIN CERTIFICATE-----` and `-----END CERTIFICATE-----`. These comments should be included when pasting your certificate text into Metabase.

| Provider               | Name                |
| ---------------------- | ------------------- |
| [Auth0](saml-auth0.md) | Signing Certificate |
| [Okta](saml-okta.md)   | X.509 Certificate   |
| OneLogin               | X.509 Certificate   |

On self-hosted Metabases, you can also set the certificate with the [`MB_SAML_IDENTITY_PROVIDER_CERTIFICATE`](../configuring-metabase/environment-variables.md#mb_saml_identity_provider_certificate) environment variable or, on Pro and Enterprise plans, in the [config file](../configuring-metabase/config-file.md).

### SAML application name

Metabase uses the application name in requests to your IdP. The default is `Metabase`. On self-hosted Metabases, you can also set it with the [`MB_SAML_APPLICATION_NAME`](../configuring-metabase/environment-variables.md#mb_saml_application_name) environment variable or, on Pro and Enterprise plans, in the [config file](../configuring-metabase/config-file.md).

### SAML identity provider issuer

The SAML identity provider issuer is a required unique identifier for the IdP. You might also see the issuer called "Entity ID." Assertions from the IdP include the issuer, and Metabase verifies that it matches the value you enter.

| Provider               | Name                        |
| ---------------------- | --------------------------- |
| [Auth0](saml-auth0.md) | Identity Provider Login URL |
| [Okta](saml-okta.md)   | Identity Provider Issuer    |
| OneLogin               | Issuer URL                  |

On self-hosted Metabases, you can also set the issuer with the [`MB_SAML_IDENTITY_PROVIDER_ISSUER`](../configuring-metabase/environment-variables.md#mb_saml_identity_provider_issuer) environment variable or, on Pro and Enterprise plans, in the [config file](../configuring-metabase/config-file.md).

### Sign SSO requests

To sign requests so that they can't be tampered with, you'll need to provide additional settings.

If your IdP encrypts SAML responses, you'll need to ensure this section is filled out.

> If you change any of these settings, either during initial setup or after editing an existing value, you will need to restart Metabase due to the way the keystore file is read.

- **SAML keystore path:** the absolute path to the keystore file to use for signing SAML requests.
- **SAML keystore password:** the magic spell that will open the keystore.
- **SAML keystore alias:** the alias for the key that Metabase should use for signing SAML requests.

On self-hosted Metabases, you can also set the keystore password and alias with the environment variables [`MB_SAML_KEYSTORE_PASSWORD`](../configuring-metabase/environment-variables.md#mb_saml_keystore_password) and [`MB_SAML_KEYSTORE_ALIAS`](../configuring-metabase/environment-variables.md#mb_saml_keystore_alias).

## SAML Single logout (SLO)

Metabase supports single logout (SLO) for SAML.

The endpoint for SLO: `/auth/sso/handle_slo`

So if your Metabase is served at `metabase.example.com` the logout service POST binding URL would be:

```
https://metabase.example.com/auth/sso/handle_slo
```

### Enable SAML SLO

SLO isn’t configurable from the Metabase interface. To enable it, you’ll need to set the following options using environment variables or your Metabase configuration file:

- [`MB_SAML_SLO_ENABLED`](../configuring-metabase/environment-variables.md#mb_saml_slo_enabled) to `true`;
- [`MB_SAML_IDENTITY_PROVIDER_SLO_URI`](../configuring-metabase/environment-variables.md#mb_saml_identity_provider_slo_uri) to your IdP’s SLO endpoint;
- [`MB_SESSION_COOKIE_SAMESITE`](../configuring-metabase/environment-variables.md#mb_session_cookie_samesite) to `none`.

For the `MB_SESSION_COOKIE_SAMESITE` setting to work with `none`, Metabase must be served over HTTPS. Browsers like Chrome will block cookies in cross-site requests if SSL is not enabled. Without HTTPS, logout requests from your IdP (such as Okta) won’t include the session cookie, which means Metabase won’t be able to end the session properly.

## Group mapping

Group mapping lets you assign people to Metabase groups based on an attribute of your users in your IdP. This setting may not correlate to group functionality provided by your IdP; you may need to create a separate user attribute to set people's Metabase groups, like `metabaseGroups`.

First, you will need to create a SAML user attribute that you will use to indicate which Metabase groups the person should be a part of. This created user attribute can be an XML string or a list of XML strings. Different IdPs have different ways of handling this, but you will likely need to edit your user profiles or find a way to map a user's groups to a list of Metabase group names.

## Configuring group mappings in Metabase

After you set up the group attribute in your IdP, configure group mappings:

1. In the **Group mapping** section, turn on the toggle.
2. Next to **Manual group mappings**, click **New**.
3. Enter one of the values from your `metabaseGroups` attribute.
4. Select the Metabase groups that people with this value should be added to.
5. Click **Add mapping**.
6. Repeat steps 2 to 5 for each group you want to map.
7. In **Group attribute name**, enter the name of the SAML attribute that contains the group names. For example, if you named the attribute `MetabaseGroupName` in Okta, enter `MetabaseGroupName`.
8. Click **Save and enable**.

**Group attribute name** is required. Until you set it, Metabase assigns no groups.

Metabase saves each mapping as soon as you add, edit, or remove it. To edit a mapping, hover over it and click the pencil icon.

On self-hosted Metabases, you can also set the group attribute name, the group mapping toggle, and the mappings themselves with the environment variables [`MB_SAML_ATTRIBUTE_GROUP`](../configuring-metabase/environment-variables.md#mb_saml_attribute_group), [`MB_SAML_GROUP_SYNC`](../configuring-metabase/environment-variables.md#mb_saml_group_sync), and [`MB_SAML_GROUP_MAPPINGS`](../configuring-metabase/environment-variables.md#mb_saml_group_mappings).

![Group mapping](https://cdn.metabase.com/docs/e63309c13fe49af5263d30701e18e0b7dd2c8e4c8b2da4280aac401b9586161f/saml-okta-groups.png)

### Remove a group mapping

To remove a mapping, hover over it and click the trash icon. Metabase asks what should happen to the Metabase group:

- **Nothing, just remove the mapping**
- **Also remove all members from this group**. Members keep their Metabase accounts.
- **Also delete the group**

Then click **Remove mapping**. Removing members or deleting a group takes effect immediately and can't be undone.

If the mapping points to a built-in group such as Administrators, Metabase doesn't offer these options. It removes the mapping without changing the group or its members.

**Also delete the group** isn't available when another mapping uses the same Metabase group.

## Creating Metabase accounts with SSO

> Paid plans [charge for each additional account](https://www.metabase.com/how-billing-works#what-counts-as-a-user-account).

A new SSO login will automatically create a new Metabase account.

Metabase accounts created with an external identity provider login don't have passwords. People who sign up for Metabase using an IdP must continue to use the IdP to log into Metabase. If someone had a password login before their first SSO login, [they keep their password](../people-and-groups/managing.md#signing-in-via-sso-keeps-your-password-login).

## Disabling password logins

> **Avoid locking yourself out of your Metabase!** Turning off password logins applies to all Metabase accounts, _including your Metabase admin account_. Before turning off password logins, make sure you can log in to your admin account using SSO.

To require people to log in with SSO, go to **Admin** > **Settings** > **Authentication** > **Overview** and disable the **Enable password authentication** toggle.

![Password disable](https://cdn.metabase.com/docs/5e0f3ee822c761b4b496e790b257c05c4b7ebf732eba3ac43889ba1073a3e927/password-disable.png)

## New account notification emails

When people log in to Metabase for the first time via SSO, Metabase will automatically create an account for them, which will trigger an email notification to Metabase administrators. If you don't want these notifications to be sent, go to **Admin** > **Settings** > **Authentication** > **User provisioning**, and toggle off **"Notify admins of new users provisioned from SSO"**

On self-hosted Metabases, you can also turn these notifications on or off with the [`MB_SEND_NEW_SSO_USER_ADMIN_EMAIL`](../configuring-metabase/environment-variables.md#mb_send_new_sso_user_admin_email) environment variable or, on Pro and Enterprise plans, in the [config file](../configuring-metabase/config-file.md).

## Example code using SAML

You can find example code that uses SAML authentication in the [SSO examples repository](https://github.com/metabase/sso-examples).

## Troubleshooting SAML issues

- [Troubleshooting SAML](../troubleshooting-guide/saml.md).
