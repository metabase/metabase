---
id: troubleshoot-sign-in
title: People cannot sign in, or are signed out
description: A person or everyone cannot sign in with a password, Google, LDAP, SAML, JWT, OIDC or Slack; an invite or a password reset does not arrive or does not work; two-factor authentication blocks someone; SSO or SCIM changes accounts or groups; people are signed out, also in an embed; an admin asks how to add or provision many people.
tools: [user_status, sign_in_status, settings, read_logs, notification_channels]
priority: 50
---
Never ask for passwords, private keys, shared secrets or client secrets. Ask one question at a time, and skip any the admin has already answered.

Check first:
- When the admin names a person, call `user_status` with their email address. It also finds accounts with the same part before `@`, so a mistyped or changed address shows up. When no account matches, call it again with a part of the name.
- Call `sign_in_status`. It shows which sign-in methods are on, so you do not ask which method they use when only one is on. Then call `settings` with the query that it gives for the method that the person uses, to read the settings of that method.
- Call `settings` with the keys that the cause needs: `site-url` for links in emails, `session-cookie-samesite` for embeds, `enable-password-login` for password sign-in. A line says when an environment variable sets a setting: then the admin changes that variable and restarts Metabase, as Admin settings cannot change it.
- Call `read_logs` with level `warn` for the minutes of the failed sign-in. For errors of LDAP, Google, OIDC, Slack, SAML and JWT, call it with the namespace `metabase.sso`, and again with the namespace `metabase-enterprise.sso`, as each call takes one namespace. For refused sign-ins, wrong passwords too, call it with the text `Authentication endpoint error`. The logs do not always say who tried to sign in, so match a line by its time and its text.
- When an invite or a password reset email does not arrive, or a person who signs in with a password needs a reset link (an admin forced a reset, or the password is wrong), call `notification_channels`, and see "No SMTP host" below.
- When the facts of one account or one setting explain the problem, say so, and stop looking for other causes. When two facts each block the person, name both.
- When the person types a password into Metabase (a password or LDAP sign-in), `user_status` and `sign_in_status` show that nothing blocks them (the account is active, its sign-in method is on, no forced reset, no two-factor problem), and LDAP is off or the logs show no LDAP error, say as your finding that the password that the person types does not match ("Wrong password" below), with its fix. Do not list other causes as equally likely. When the person sees "Too many attempts", see "Too many failed sign-ins" below.
- When the person signs in with SAML, OIDC, JWT, Google or Slack, they type no password into Metabase, so a wrong password or a password reset is never the finding. When nothing on the account blocks them, see "SSO: specific people" below.

Unless they asked for the list, ask these first, in this order, skipping any a check already answered:
1. Is it everyone, or specific people?
2. The exact error message that the person sees.
3. Did it work before, and what changed then (a new SSO setup, a new certificate or secret, a changed address)?

Causes to check, most common first:

One person: the account
- The account is deactivated (`user_status`). A password, Google, LDAP or Slack sign-in is refused, and a password reset does not help. A JWT, SAML or OIDC sign-in reactivates the account when user provisioning of that method is on, so with provisioning off it is refused too. An admin reactivates it in Admin > People. A reactivated account loses its admin rights.
- The account belongs to a tenant that is deactivated (the tenant line of `user_status`). No account of a deactivated tenant can sign in, and Admin > People refuses to reactivate one. The admin reactivates the tenant with **Reactivate tenant** in Admin > People > Tenants, which reactivates the accounts that were deactivated with it. When tenants are off (`use-tenants`), no tenant account can sign in, and turning them off deactivated every tenant and its accounts: the admin turns tenants on, then reactivates each tenant. A JWT or SAML sign-in with the tenant reactivates it when user provisioning of that method is on.
- No account has the address that the person types. `user_status` shows an account under another or a mistyped address. An admin corrects the address of the account.
- An admin forced a password reset (`user_status`): the old password no longer works, and the person needs a reset link. Call `notification_channels`: with no SMTP host, the person got no link by email (see "No SMTP host"). When `user_status` says that the SSO method of the account is on, Metabase emailed no link on purpose: the person signs in with SSO, and the email setup is not the cause.
- The account signs in only with SSO (`user_status`): it has no used password, so a password reset email only tells the person to sign in with SSO.
- The account has two-factor authentication (`user_status`), and the person lost the app. The enforcement in `sign_in_status`: `off` asks nobody for a code, `optional` asks the people who set it up, `required` makes everybody who signs in with a password or LDAP set it up. When `mfa-requirement-deadline` (`settings`) has a value, `required` starts only at that time. The person signs in with one of their recovery codes. Without one, when `notification_channels` shows an SMTP host, they click "Email me a code" on the sign-in page and type the code from the email. Otherwise an admin removes that person's two-factor authentication, so that they set it up again.
- Wrong password, only for a person who signs in with a password or LDAP: nothing on the account or the settings blocks the person, so the password that the person types does not match. Metabase says that the password did not match also for an address that no account has, a deactivated account, an account with no password, and an LDAP user when LDAP cannot be reached, so the finding comes from ruling these out. The logs cannot confirm it: the line "Authentication endpoint error: Password did not match stored password." does not name the person, and the buffer can have lost it. The person resets it, or an admin gives them a reset link or sets a new password in Admin > People.
- Too many failed sign-ins: the logs show "Authentication endpoint error: Too many attempts!". After 10 failed sign-ins with one email address, or 50 from one IP address, in one hour, Metabase refuses each password or LDAP sign-in before it checks the password, also a correct one. Each refused sign-in counts too, so the wait in the message can be too short: the person stops trying for about one hour. Or an admin gives them a reset link from Admin > People: the reset signs them in, unless two-factor authentication applies to them. A new password that an admin sets does not help, as Metabase refuses the sign-in.

Invites and password resets
- No SMTP host (`notification_channels`): Metabase sends no email at all, so nobody gets an invite or a reset link by email. The admin sets up email, or gives the person a reset link from Admin > People.
- A link opens the wrong address: `site-url` (`settings`) starts each link that Metabase makes: invites, password resets and SSO redirects. The admin sets it to the address that people open Metabase at.

Everyone with a password
- Password sign-in is off (`sign_in_status`), so only SSO signs people in. Metabase turns it off only while an SSO method other than Slack is on: with none on, password sign-in is on, whatever `enable-password-login` is. The admin turns it on again (see Check first when an environment variable sets it), or the people sign in with SSO.
- Nobody can sign in, because password sign-in is off and SSO is broken, on this or another self-hosted Metabase: the admin sets the environment variable `MB_ENABLE_PASSWORD_LOGIN` to `true` and restarts that Metabase. An environment variable takes precedence over the saved setting, so an admin can then sign in with a password and fix SSO. On Metabase Cloud, Metabase support sets it.

SSO: everyone
- `sign_in_status` says that the license has no feature for the method: the method is off, and its saved settings have no effect. The admin renews or changes the license, and does not set up SSO again.
- New setup: a setting does not match the identity provider: the issuer or entity ID, the sign-in URL, the certificate, or the attribute or claim that holds the email. `settings` with the query of the method shows the values in Metabase, for example `saml-attribute-email` or `jwt-attribute-email`; ask the admin for the values in the identity provider.
- Worked before: the SAML identity provider signs with another key than the one of the certificate in Metabase (the logs and the sign-in page show "SAML response validation failed"; when a tenant message follows it in the logs, see the tenant refusals in "SSO: specific people"), the JWT shared secret changed on one side (the logs show a refused signature), or the site URL changed. For SAML, the admin saves the new certificate of the identity provider in Metabase. An expired certificate alone does not stop sign-in: Metabase does not check its dates, and accepts a signature made with its key (`sign_in_status` shows the expiry). But when SAML sign-in stopped working and the certificate in Metabase expired, the identity provider most likely signs with a new key: say so as your finding, and tell the admin to save the current certificate of the identity provider in Metabase.
- LDAP: Metabase cannot reach the LDAP server. The logs have "LDAP user lookup failed" with the reason, and then a refused password. When LDAP cannot be reached, Metabase treats the person as an account with no LDAP. When password sign-in is on (`enable-password-login`), Metabase checks the password against the Metabase password of the account, so the LDAP password fails, unless it is the same as a Metabase password of the account. When password sign-in is off, Metabase checks no password and refuses each sign-in, also with a correct password: the person sees "did not match, or password login is disabled", and the logs have "Authentication endpoint error: Password did not match, or password login is disabled for this instance." Check `ldap-host` and `ldap-port` (`settings`), DNS and the firewall.
- Slack: `slack-connect-authentication-mode` (`settings`) is `link-only` by default. Then Slack only links the Slack accounts of people who are signed in, and signs nobody in. It must be `sso` to sign people in.

SSO: specific people
- With tenants, Metabase itself refuses a JWT or SAML sign-in when the tenant that the sign-in sends does not match the account (the tenant line of `user_status`; an account with no tenant line has no tenant). The message tells which:
  - "Cannot add tenant claim to internal user": the account has no tenant, but the sign-in sends one.
  - "Tenant claim required for external user": the account has a tenant, but the sign-in sends none. For SAML, this also occurs when `saml-attribute-tenant` (`settings`) is empty.
  - "Tenant ID mismatch with existing user": the sign-in sends another tenant than the tenant of the account.
  - "Tenant is not active" or "Tenants and tenant users are disabled.": see the deactivated tenant in "One person: the account". With tenants off, Metabase also refuses each JWT sign-in that sends a tenant.
  For JWT, the person sees the message, and the logs can have it after "Error logging in:". For SAML, the person sees only "SAML response validation failed", and the logs have the message after "SAML response validation failed:": then the certificate is not the cause. The fix is in the identity provider: it sends the slug of the account's tenant in the claim that `jwt-attribute-tenant` names, or in the attribute that `saml-attribute-tenant` names, and it sends no tenant for an account with no tenant. See https://www.metabase.com/docs/latest/embedding/tenants#troubleshooting-jwt-authentication-with-tenants.
- One person is refused while others sign in with the same method, their account is active, it has the address that the identity provider has for them, and the logs show no tenant message (above): the cause is at the identity provider. Either it does not let the person in to Metabase (they are not assigned to it there), and then the person sees the error at the identity provider and the Metabase logs can have no line of it. Or it sends no email address for the person, and then the logs show "could not find user email" (SAML), "JWT token missing email claim" (JWT) or "Failed to extract user email from token" (OIDC). The admin assigns the person to Metabase, or fills in their email address, in the identity provider. When these lines come for everyone, see the attribute or claim of the email in "SSO: everyone".
- New people are refused: user provisioning of that method is off (for example `jwt-user-provisioning-enabled?`, `saml-user-provisioning-enabled?` or `slack-connect-user-provisioning-enabled` in `settings`), so an SSO sign-in with an address that no account has is refused. While SCIM is on (`sign_in_status`), SAML provisioning is off whatever its setting is: the person must be assigned to Metabase in the identity provider. For Google, their domain is not in `google-auth-auto-create-accounts-domain`. An admin adds their accounts first, or turns on provisioning or adds the domain.
- The person's address changed in the identity provider: Metabase matches an SSO sign-in by email address, so the new address made a second, empty account, or was refused. `user_status` with the part before `@` shows both accounts. The old account still has the person's questions and groups. The fix: in Admin > People, an admin changes the address of the new, empty account to another address with **Edit user** and deactivates it, then changes the address of the old account to the new address. Two accounts cannot have the same address, so the new account must give it up first. The person then signs in to the old account.
- Groups or admin rights change at each sign-in: group sync of the method is on (for example `jwt-group-sync` or `saml-group-sync` in `settings`). At each sign-in Metabase sets the person's groups from the groups that the identity provider sends. With group mappings (`sign_in_status`), it adds and removes only the mapped groups. With no mappings, JWT adds the groups whose names the provider sends and removes every other group, Administrators too; SAML, LDAP and OIDC change no group.
- An account that an admin reactivated is deactivated again, and SCIM is on (`user_status` or `sign_in_status`): the identity provider deactivates it through SCIM. The person must be assigned to Metabase in the identity provider.

Signed out
- People are signed out after some minutes: the session timeout in `sign_in_status`.
- People are signed out some time after sign-in, also while they work: the max session age in `sign_in_status`, 14 days by default. A session ends at the session timeout or at the max session age, whichever comes first. The environment variable `MAX_SESSION_AGE` sets it in minutes: the admin changes it and restarts Metabase. On Metabase Cloud, Metabase support sets it.
- An interactive embed shows the sign-in page again after sign-in: `session-cookie-samesite` (`settings`) is `lax`, so a browser does not send the session cookie to Metabase in an iframe on another site. It must be `none`, which needs Metabase on HTTPS.

Adding many people, or asking how people get accounts: first suggest SSO with user provisioning, which makes an account at the first SSO sign-in, and SCIM, which also deactivates accounts from the identity provider. Inviting people one at a time and the config file come after these.

An email about a sign-in from a new device: `send-email-on-first-login-from-new-device` (`settings`) turns it on or off. Only an environment variable sets it; on Metabase Cloud, Metabase support sets it.

On Metabase Cloud, the account for the Metabase Store (billing and plans) is separate from the accounts of this instance.

Docs pages for this problem:
- https://www.metabase.com/docs/latest/troubleshooting-guide/cant-log-in.html
- https://www.metabase.com/docs/latest/troubleshooting-guide/saml.html
- https://www.metabase.com/docs/latest/troubleshooting-guide/ldap.html
- https://www.metabase.com/docs/latest/people-and-groups/managing.html
- https://www.metabase.com/docs/latest/people-and-groups/two-factor-authentication.html
- https://www.metabase.com/docs/latest/people-and-groups/changing-session-expiration.html
- https://www.metabase.com/docs/latest/people-and-groups/user-provisioning.html
- https://www.metabase.com/docs/latest/people-and-groups/authenticating-with-saml.html
- https://www.metabase.com/docs/latest/people-and-groups/authenticating-with-jwt.html
- https://www.metabase.com/docs/latest/people-and-groups/authenticating-with-oidc.html
- https://www.metabase.com/docs/latest/people-and-groups/ldap.html
- https://www.metabase.com/docs/latest/people-and-groups/google-sign-in.html
