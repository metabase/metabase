---
title: Account settings
summary: Update your profile, change your password, view login history, manage notifications, and customize your Metabase experience.
redirect_from:
  - /docs/latest/users-guide/account-settings
---

# Account settings

To access your account settings, click the **profile or grid icon** in the top right corner, then click your **profile name and email.**

![The profile menu with your name and email at the top](./images/account-menu.png)

## Account profile

You can set your first and last names, change your email address, and set your language. See our list of [supported languages](../configuring-metabase/localization.md).

![The Profile tab in account settings](./images/account-profile.png)

## Theme

You can choose to display Metabase in light or dark mode.

To quickly toggle dark mode, use the [command palette](../exploration-and-organization/exploration.md#command-palette).

The theme only applies to your account. The theme doesn't apply to chart colors or embedded Metabases.

## Account password

You can change your password here. Note that if your Metabase uses Single Sign-On (SSO), your administrator will have disabled this password section, as your identity provider will manage logins.

![Changing your password on the Authentication tab](./images/account-password.png)

If you log in through LDAP, you won't see this password section either, since your directory manages your password. You may get an **Authentication** tab to enroll in 2FA if your admin has [turned it on](../authentication/two-factor-authentication.md#turn-on-two-factor-authentication).

If you're having trouble logging in, see our [People can't log into Metabase](../troubleshooting-guide/cant-log-in.md).

## Two-factor authentication

> Two-factor authentication is available on the Starter plan on Metabase Cloud, and on all Pro and Enterprise plans (both self-hosted and on Metabase Cloud).

If your admin has turned on [two-factor authentication](../authentication/two-factor-authentication.md) (2FA), you'll see an **Authentication** tab in your account settings. 2FA adds a second step to logging in: after your password, you enter a code from an authenticator app, so your password alone won't let someone into your account.

### Set up two-factor authentication on your account

1. Click the grid icon in the upper right.
2. Click your profile.
3. On the **Authentication** tab, click **Set up two-factor authentication**.
4. Confirm your password.
5. Scan the QR code with an authenticator app like Google Authenticator, 1Password, or Authy. If you can't scan it, enter the key manually in your authenticator app.
6. Enter the six-digit code from the app.
7. Save your recovery codes. Metabase shows these ten codes only once, so copy them and store them somewhere safe. Each recovery code only works once. If you [regenerate recovery codes](#regenerate-recovery-codes), the old codes will no longer work.

If your admin requires 2FA, Metabase prompts you to set up 2FA the next time you log in.

### Logging in with two-factor authentication

Once you set up two-factor authentication, Metabase will ask for a code every time you log in. After you enter your email and password:

- Enter the six-digit code from your authenticator app.
- Lost your app? Click **Use a recovery code instead** and enter one of your saved codes.
- If your admin set up email, click **Email me a code** to get a one-time code in your inbox.

### Regenerate recovery codes

Recovery codes are single-use, so it's worth generating a fresh set if you're running low or think someone else has seen them. On the **Authentication** tab, click **Generate recovery codes** and confirm with a current authenticator or recovery code. Generating new codes invalidates the old ones.

### Turn off two-factor authentication

In your account settings, on the **Authentication** tab, click **Disable**. Your account will be protected by your password only, and your recovery codes will stop working.

If your admin requires 2FA, you can't disable it.

## Slack account

If you've connected your Slack account to chat with [Metabot in Slack](../ai/metabot-slack.md), the **Authentication** tab in your account settings shows whether your Slack account is connected to Metabase.

![Slack connection on the Authentication tab](./images/slack-account.png)

If the **Authentication** tab says your Slack connection is no longer active, an admin has turned off [Metabot in Slack](../configuring-metabase/slack.md#set-up-metabot-in-slack), removed its Slack app credentials, or changed the signing secret.

To connect again, message Metabot in Slack and click **Connect to Metabase**. If Metabot doesn't reply, Metabot in Slack is turned off, so ask your admin to turn it back on.

### Disconnect your Slack account

1. Click the **grid** icon in the upper right.
2. Click your profile.
3. On the **Authentication** tab, click **Disconnect**.
4. Click **Disconnect** again to confirm. To chat with Metabot in Slack again, you'll need to connect your Slack account again.

## Account login history

The login history lists each login, along with some location information (if available), and some client information (like Browser (Firefox/Windows)). If you see any suspicious login attempts, change your password and notify your administrator.

![Login history in account settings](./images/account-login-history.png)

### A note about new login emails

Whenever you log in from a new device, Metabase will send you an email just to let you know someone (presumably you) has logged in from an unrecognized device. If you see this email, but don't remember logging in, or don't recognize the device, change your password and let your administrator know. Admins of self-hosted Metabases can turn off these emails with the [`MB_SEND_EMAIL_ON_FIRST_LOGIN_FROM_NEW_DEVICE`](../configuring-metabase/environment-variables.md#mb_send_email_on_first_login_from_new_device) environment variable.

## Disable animations in Metabase

This isn't an in-Metabase setting, but just so you know: you can disable UI animations in Metabase (like sidebars sliding around, or rotating spinners) by changing the settings for your operating system so it respects the `prefers-reduced-motion` CSS media feature. This change will also affect other applications, not just Metabase. Check out the instructions for how to set the user preferences for your operating system in the [MDN Web Docs](https://developer.mozilla.org/en-US/docs/Web/CSS/@media/prefers-reduced-motion#user_preferences).

## Notifications

If you subscribe or are added to dashboard subscriptions or alerts, you’ll be able to manage those notifications here (as well as on the relevant question or dashboard themselves).

Metabase excludes notifications for [comments](../documents/introduction.md#comment-notifications) from this page.
