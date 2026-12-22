---
title: SAML with Auth0
summary: Step-by-step setup for SAML single sign-on between Auth0 and Metabase.
redirect_from:
  - /docs/latest/enterprise-guide/saml-auth0
---

# SAML with Auth0

{% include plans-blockquote.html feature="SAML authentication" %}

1. [Configure SAML in Auth0](#working-in-the-auth0-console) (the identity provider).
2. [Configure SAML in Metabase](./authenticating-with-saml.md#setting-up-saml-with-your-idp-in-metabase) (the service provider).

For more information, check out our guide for [authenticating with SAML](./authenticating-with-saml.md).

## Working in the Auth0 console

### Create an application

After you log in to your Auth0 account, navigate to **Applications** and select **Create Application**.

![Auth0 Applications Page](https://cdn.metabase.com/docs/65ac885cc939a07870f4ce486b47e508d34d73304a6a6361ed49f2feac94704b/auth0createapp.png?w=3264&h=1936)

Enter “Metabase” as the application name with type “Regular Web Applications”.

![Auth0 Application Selection](https://cdn.metabase.com/docs/048392d672b0d7e9d1a19fa87070371687aa61ee567856725c46c5de27bff1ae/auth0regularapp.png?w=3264&h=1936)

Now go to the Settings tab inside Auth0's Metabase App and fill in the following values:

- Application Login URI: the URL of your Metabase instance.
- Allowed Callback URLs: the URL that's below **Identity provider (IdP) configuration** in SAML settings inside Metabase (it ends with `/auth/sso`).

![Auth0 SAML Settings Page](https://cdn.metabase.com/docs/b162c58431da030ed851857ef2043670f66028830a276e6ae554bc959a8dd9d7/auth0callbackurl.png?w=3264&h=1936)

Scroll to the bottom of the page and click **Save Changes**.

### Enable SAML in Auth0

Next, we need to activate the SAML2 Web App Addon. Scroll back to the top of the settings page and select **Addons** from the navigation menu.

In the **Addons** section, select the **SAML 2 Web App** to load the settings popup.

![Auth0 Application Addons](https://cdn.metabase.com/docs/b2f961197107916913aa430abb6af27edf855b7cd490b2e3d2dffa93c05332dc/auth0saml2addon.png?w=3264&h=1936)

### Mapping fields from users in Auth0 to Metabase

On the top of the **Settings** section on this page, you need to re-enter the value you included in **Allowed Callback URLs** in the field named **Application Callback URL**. Copy and paste the following JSON file in the settings box so that Auth0 can send the correct mappings to Metabase when a user logs in:

```
{
    "mappings": {
        "email":"http://schemas.xmlsoap.org/ws/2005/05/identity/claims/emailaddress",
        "given_name":"http://schemas.xmlsoap.org/ws/2005/05/identity/claims/givenname",
        "family_name":"http://schemas.xmlsoap.org/ws/2005/05/identity/claims/surname",
        "groups":"http://schemas.xmlsoap.org/claims/Group"
    }
}
```

If you need to set additional user properties, you can always return to this step to add additional fields to the mappings object.

![Auth0 SAML Mappings](https://cdn.metabase.com/docs/85120d8dc04c03afc95c1c08bbe3826544afaf99abf3ecefe226310d308d93bc/auth0samlmappings.png?w=3264&h=1936)

## Configuring Metabase

Next, in the Auth0 Addon: SAML2 Web App popup, click on the **Usage** tab and then configure in Metabase (column on the left) the values that this tab provides (column on the right).

![Auth0 SAML usage](https://cdn.metabase.com/docs/811a75dedbaa6f03b4e8ad9af28bd38d76969d9b9dc1d5b7565fa3550c370f35/auth0samlusage.png?w=3264&h=1936)

| Metabase                           | Auth0                                                                                      |
| ---------------------------------- | ------------------------------------------------------------------------------------------ |
| SAML identity provider URL         | Identity Provider Login URL                                                                |
| SAML identity provider issuer      | Issuer                                                                                     |
| SAML identity provider certificate | Open the Identity Provider Metadata link and copy the string under the X509Certificate tag |

The "SAML application name" value can be left as the default (Metabase).

Save your settings, then [enable SAML](authenticating-with-saml.md) in Metabase, and you should be good to go!

## Troubleshooting SAML issues

- [SAML troubleshooting page](../troubleshooting-guide/saml.md).
