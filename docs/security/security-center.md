---
title: Security center
summary: See all security advisories published by Metabase, subscribe to notifications, and check your Metabase's security settings.
redirect_from:
  - /docs/latest/installation-and-operation/security-center
---

# Security center

{% include plans-blockquote.html feature="Security center" self-hosted-only="true" %}

_Admin > Security_

The Security Center is the main way we (Metabase the company) let people who are self-hosting Metabase know about important security patches. You can configure Metabase to send notifications to specific email addresses or a Slack channel whenever a new security advisory is published.

![Security center](https://cdn.metabase.com/docs/93f3d113408fe1928e47d0fafbd2db6f3c0742de990c03be71a24657145e5759/security-center.png)

Security center also runs [health checks](#check-your-metabases-security-settings) that compare your Metabase's settings with our [security best practices](./security-best-practices-self-hosting.md).

Security center is available for (and relevant to) self-hosted Metabases on Pro/Enterprise plans. Metabase Cloud instances are automatically patched as soon as issues are discovered and resolved. Air-gapped Metabases will not get the security center (regardless of the plan) because security center needs to check Metabase's security registry for updates, which would violate air-gapping.

## Who can see the security center

Admins and people in groups with [Monitoring access](../permissions/application.md#monitoring-access) can open the security center. People with Monitoring access can view security advisories and health checks, but only admins can:

- Click **Check now** to check for new advisories
- Dismiss advisories
- Change **Notification settings**
- Click **Refresh** to run the health checks again
- Use the **Open settings** and **Open permissions** buttons that fix a failing health check

For a failing health check, people with Monitoring access see the fix under **How an admin can fix this**, so they can pass it on to an admin.

If Metabase is embedded in an iframe, only admins can open the security center.

## Check your Metabase's security settings

_Admin > Security > Health checks_

Health checks look at how your Metabase is configured, and tell you which settings don't follow our [security best practices](./security-best-practices-self-hosting.md). Admins and people in groups with [Monitoring access](#who-can-see-the-security-center) can see health checks.

Metabase runs most health checks each time you open the page, so after you fix a setting, reload the page to see the result. The check for new security notifications runs in the background every six hours. To check for new security notifications now, an admin (and only an admin) can click **Refresh**.

A red dot next to **Security** in the Admin menu means that at least one health check is failing, or that a security advisory affects your Metabase. Health checks don't send email or Slack notifications.

Health checks come in three groups. In each group, the most severe checks come first.

- **Failing**: Your Metabase doesn't follow the practice.
- **Couldn't check**: Metabase couldn't tell whether your Metabase follows the practice. For example, Metabase can't check whether your version is supported if **Check for updates** is off in _Admin > Settings > Updates_.
- **Passed**: Your Metabase follows the practice.

### Health checks that Metabase runs

| Health check                                      | Fails when                                                                                                                                                                                   |
| ------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Database connection details should be encrypted   | [`MB_ENCRYPTION_SECRET_KEY`](../databases/encrypting-details-at-rest.md) isn't set.                                                                                                          |
| Session secret key should be set                  | [`MB_SESSION_SECRET_KEY`](../configuring-metabase/environment-variables.md#mb_session_secret_key) isn't set.                                                                                 |
| Legacy startup encryption should be turned off    | [`MB_DISABLE_LEGACY_STARTUP_ENCRYPTION`](../configuring-metabase/environment-variables.md#mb_disable_legacy_startup_encryption) isn't `true`.                                                |
| Site URL should use HTTPS                         | The [site URL](../configuring-metabase/environment-variables.md#mb_site_url) isn't set, or doesn't start with `https:`.                                                                      |
| All requests should be redirected to HTTPS        | [**Redirect to HTTPS**](../configuring-metabase/settings.md#redirect-to-https) is off.                                                                                                       |
| People should sign in with SSO                    | None of SAML, OIDC, or JWT [authentication](../authentication/start.md#sso-for-metabase-pro-and-enterprise-plans) is on.                                                                     |
| Users should be provisioned with SCIM             | [SCIM user provisioning](../authentication/user-provisioning.md) is off. Shown only if your plan includes SCIM.                                                                              |
| Two-factor authentication should be required      | [Two-factor authentication](../authentication/two-factor-authentication.md) isn't required. Shown only if your plan includes two-factor authentication, and password or LDAP login is on.    |
| All Users should have limited permissions         | The [All Users group](../people-and-groups/managing.md#special-default-groups) has [Curate access](../permissions/collections.md#curate-access) to Our analytics, or can query any database. |
| Metabase version should be supported              | Your Metabase version has reached end of life.                                                                                                                                               |
| Security Center notifications should be delivered | No [notification channel](#get-notified-about-security-issues) is set up, a channel's settings fail, or an open advisory couldn't be delivered.                                              |

### Fix a failing health check

1. Go to _Admin > Security > Health checks_.
2. Under **Failing**, find the check, and read **How to fix**. Checks with a **Requires a restart** badge, like the ones for environment variables, pass only after you restart Metabase with the fix.
3. Optional: Click **Show details** to see what Metabase found. For the All Users check, each item has an **Open permissions** button that takes you to the permissions to change.
4. Click **Open settings** to go to the setting that fixes the check, or **Read the docs** for more about the practice. Not every check has both buttons.
5. After you change a setting in Metabase, reload the page. If the fix worked, the check moves to **Passed**.

## See security issues affecting your instance

Security center in **Admin > Security** will display _all_ security advisories published by Metabase, regardless of whether they're affecting your instance.

You can opt in to get email or Slack notifications when new issues affect your instance.

![Security center](https://cdn.metabase.com/docs/93f3d113408fe1928e47d0fafbd2db6f3c0742de990c03be71a24657145e5759/security-center.png)

To check whether your instance is affected by a security issue, Metabase analyzes the instance's configuration: version, settings, databases connected, features used, etc. For example, if an advisory involving impersonation on PostgreSQL is posted, Metabase will check whether your instance has a PostgreSQL database connected, and whether it has impersonation enabled. If Metabase finds an issue that impacts your Metabase, it will highlight the issue in the security center and send you a notification (if you've set up notifications, which you should do).

Metabase checks for new security advisories periodically, but you can also force the check by clicking **Check now** in the security center.

You can dismiss security issues by clicking **Dismiss** on an issue. Keep in mind that you can't un-dismiss the issue, so only dismiss an issue once you've gone through remediation steps.

While an advisory is unresolved, admins see a banner at the top of Metabase: "A security update is available. See Security Center for more details." An advisory is unresolved if it affects your Metabase, or if Metabase couldn't check whether it does, and no admin has dismissed it. To see the advisories, click **Security Center** in the banner. The banner doesn't show on the security center pages, and it goes away once an admin dismisses each unresolved advisory. If Metabase has another banner to show admins, like one about your license or payment, Metabase shows that banner instead.

## Remedy security issues

Every security issue posted in **Admin > Security** will come with remediation steps. These steps will usually just involve upgrading your Metabase.

See [Upgrading a self-hosted Metabase](../installation-and-operation/upgrading-metabase.md#upgrading-a-self-hosted-metabase).

If you have questions or need help, you can always [reach out to us](https://www.metabase.com/help-premium) and we'll get you sorted.

## Get notified about security issues

_Admin > Security_

To get notified about security issues affecting your instance, you must set up at least one notification channel for your Metabase. See [Set up email](../configuring-metabase/email.md) or [Set up Slack](../configuring-metabase/slack.md).

If your Metabase has neither email nor Slack set up, admins see a banner in the security center: "Configure notifications to be alerted about security vulnerabilities in your Metabase instance". To set up a channel from there, click **Configure** in the banner. The **Notification settings** window opens, with links to **Set up email** and **Set up Slack**.

Once you set up a notification channel for your Metabase:

1. Go to **Admin > Security**.
2. At the top of security center, click **Notification settings**.
3. Select Email and/or Slack:

   - **Email**: you can choose whether to send emails to all admins of your Metabase, and add any additional emails, including non-Metabase users. For example, you can add people from the security team at your org.
   - **Slack**: pick a channel or a user to send notifications to.

   ![Security notification](https://cdn.metabase.com/docs/4ff3add489fffd89324007b24c222d38cd0d375cd98882bb027283cf76165262/security-notify.png)

4. (Optional, but you should do this) Click **Send the test notification** to make sure the messages actually arrive.
5. Save.

You'll only get notifications about new issues _affecting your instance_. New issues that don't affect your instance will be visible in the security center, but you won't get notified about them.

## Further reading

- [Security](https://www.metabase.com/security)
- [Upgrading Metabase](../installation-and-operation/upgrading-metabase.md)
