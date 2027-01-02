---
title: Metabase documentation
redirect_from:
  - /docs/latest/enterprise-guide
  - /docs/latest/users-guide
  - /docs/latest/administration-guide
  - /docs/latest/operations-guide
  - /docs/latest/faq
nav: false
---

# Metabase documentation

![Metabase dashboard](https://cdn.metabase.com/docs/b6425f1eb36010d85845ce6b69f84a947262002069a8531de23efb3697e38620/metabase-product-screenshot.png)

Metabase is an open-source business intelligence platform. You can use Metabase to ask questions about your data, or embed Metabase in your app to let your customers explore their data on their own.

## First steps

### Metabase Cloud

The easiest way to get started with Metabase is to sign up for a free trial of [Metabase Cloud](https://store.metabase.com/checkout). You get support, backups, upgrades, an SMTP server, SSL certificate, SoC2 Type 2 security auditing, and more (plus your money goes toward improving Metabase). Check out our quick overview of [cloud vs self-hosting](https://www.metabase.com/docs/latest/cloud/cloud-vs-self-hosting). If you need to, you can always switch to [self-hosting](./installation-and-operation/installing-metabase.md) Metabase at any time (or vice versa).

### [Installing Metabase](./installation-and-operation/installing-metabase.md)

Run as a JAR, using Docker, or on [Metabase Cloud](https://store.metabase.com/checkout).

### [Setting up Metabase](./getting-started/setting-up-metabase.md)

Once installed, set up your Metabase and connect to your data.

### [Getting started](./getting-started/start.md)

With your data connected, get started asking questions, creating dashboards, and sharing your work.

### [A tour of Metabase](https://www.metabase.com/learn/metabase-basics/overview/tour-of-metabase)

Metabase is a deep product with a lot of tools to simplify business intelligence, from embeddable charts and interactive dashboards, to GUI and SQL editors, to auditing and row and column security, and more.

## Documentation topics

Metabase's reference documentation.

### [Getting started](./getting-started/start.md)

- [Metabase concepts](./getting-started/concepts.md)
- [Setting up Metabase](./getting-started/setting-up-metabase.md)
- [Ask a business question](./getting-started/ask-business-question.md)
- [Find data](./getting-started/find-data.md)
- [Ask a question](./getting-started/ask-a-question.md)
- [Create a dashboard](./getting-started/create-dashboards.md)
- [Explore dashboards](./getting-started/explore-data.md)
- [Filter and limit data](./getting-started/filter.md)
- [Summarize data](./getting-started/summarize.md)
- [Add custom columns](./getting-started/custom-columns.md)
- [Use dashboard filters](./getting-started/dashboard-filters.md)

### [Queries and charts](./questions/start.md)

- [Introduction](./questions/introduction.md)
- Exploring data
  - [Basic exploration](./exploration-and-organization/exploration.md)
  - [Metrics explorer](./questions/metrics-explorer.md)
  - [X-rays](./exploration-and-organization/x-rays.md)
- Query builder
  - [Overview](./questions/query-builder/editor.md)
  - [Filtering](./questions/query-builder/filters.md)
  - [Summarizing and grouping](./questions/query-builder/summarizing-and-grouping.md)
  - [Joining data](./questions/query-builder/join.md)
  - [Custom expressions](./questions/query-builder/expressions.md)
  - [List of expressions](./questions/query-builder/expressions-list.md)
- SQL and native queries
  - [SQL editor](./questions/native-editor/writing-sql.md)
  - [SQL parameters](./questions/native-editor/sql-parameters.md)
  - [Field filters](./questions/native-editor/field-filters.md)
  - [Basic SQL parameters](./questions/native-editor/basic-sql-parameters.md)
  - [Time grouping parameters](./questions/native-editor/time-grouping-parameters.md)
  - [Table variables](./questions/native-editor/table-variables.md)
  - [Optional variables](./questions/native-editor/optional-variables.md)
  - [Filter widgets](./questions/native-editor/filter-widgets.md)
  - [Referencing models and questions](./questions/native-editor/referencing-saved-questions-in-queries.md)
  - [Snippets](./questions/native-editor/snippets.md)
- Visualizations
  - [Overview](./questions/visualizations/visualizing-results.md)
  - [Box plot](./questions/visualizations/box-plot.md)
  - [Details chart](./questions/visualizations/detail.md)
  - [Funnel chart](./questions/visualizations/funnel.md)
  - [Gauge chart](./questions/visualizations/gauge.md)
  - [Line, bar, and area charts](./questions/visualizations/line-bar-and-area-charts.md)
  - [Maps](./questions/visualizations/map.md)
  - [Number chart](./questions/visualizations/numbers.md)
  - [Pie and sunburst charts](./questions/visualizations/pie-or-donut-chart.md)
  - [Pivot tables](./questions/visualizations/pivot-table.md)
  - [Progress bar](./questions/visualizations/progress-bar.md)
  - [Sankey chart](./questions/visualizations/sankey.md)
  - [Scatterplot](./questions/visualizations/scatterplot-or-bubble-chart.md)
  - [Table](./questions/visualizations/table.md)
  - [Treemap](./questions/visualizations/treemap.md)
  - [Trend chart](./questions/visualizations/trend.md)
  - [Waterfall chart](./questions/visualizations/waterfall-chart.md)
  - Visualization settings
    - [Formatting](./questions/visualizations/visualization-settings/formatting.md)
    - [Axes](./questions/visualizations/visualization-settings/axes.md)
    - [Legends](./questions/visualizations/visualization-settings/legend.md)
    - [Series](./questions/visualizations/visualization-settings/series.md)
    - [Goal lines](./questions/visualizations/visualization-settings/goal-lines.md)
    - [Trend lines](./questions/visualizations/visualization-settings/trend-lines.md)
    - [Tooltips](./questions/visualizations/visualization-settings/tooltips.md)
  - [Custom visualizations](./questions/visualizations/custom.md)
  - [Drill-through](./questions/visualizations/drill-through.md)
- [Dashboards](./dashboards/start.md)
  - [Overview](./dashboards/introduction.md)
  - [Dashboard cards](./dashboards/dashboard-cards.md)
  - [Dashboard layout](./dashboards/dashboard-layout.md)
  - [Using dashboards](./dashboards/using-dashboards.md)
  - [Dashboard heading and text cards](./dashboards/dashboard-markdown.md)
  - [Format text with Markdown](./dashboards/markdown.md)
  - [Dashboard filters](./dashboards/filters.md)
  - [Linked filters](./dashboards/linked-filters.md)
  - [Dashboard interactivity](./dashboards/interactive.md)
  - [Charts with multiple series](./dashboards/multiple-series.md)
  - [Dashboard subscriptions](./dashboards/subscriptions.md)
  - [Actions on dashboards](./dashboards/actions.md)
- [Documents](./documents/start.md)
  - [Overview](./documents/introduction.md)
- Send and export
  - [Alerts](./questions/alerts.md)
  - [Dashboard subscriptions](./dashboards/subscriptions.md)
  - [Exporting data](./questions/exporting-results.md)
- [Organization](./exploration-and-organization/start.md)
  - [Keyboard shortcuts](./exploration-and-organization/keyboard-shortcuts.md)
  - [Collections](./exploration-and-organization/collections.md)
  - [Data reference](./exploration-and-organization/data-model-reference.md)
  - [Events and timelines](./exploration-and-organization/events-and-timelines.md)
  - [Content verification](./exploration-and-organization/content-verification.md)
  - [History](./exploration-and-organization/history.md)
  - [Delete and restore](./exploration-and-organization/delete-and-restore.md)
- Models
  - [Overview](./data-modeling/models/models.md)
  - [Model persistence](./data-modeling/models/model-persistence.md)
  - Model actions
    - [Overview](./data-modeling/models/actions/introduction.md)
    - [Basic actions](./data-modeling/models/actions/basic.md)
    - [Custom actions](./data-modeling/models/actions/custom.md)

### Semantic layer

- [Build a semantic layer](./data-modeling/guide.md)
- [Data studio](./data-modeling/data-studio.md)
- Transforms
  - [Overview](./data-modeling/transforms/transforms-overview.md)
  - [Query transforms](./data-modeling/transforms/query.md)
  - [Python transforms](./data-modeling/transforms/python.md)
  - [Python runner](./data-modeling/transforms/python-runner.md)
  - [Jobs and runs](./data-modeling/transforms/jobs-and-runs.md)
  - [Transform inspector](./data-modeling/transforms/inspector.md)
  - [Add-ons](./data-modeling/transforms/addons.md)
- Metadata
  - [Managing tables](./data-modeling/metadata/managing-tables.md)
  - [Metadata settings](./data-modeling/metadata/metadata-editing.md)
  - [Data and semantic types](./data-modeling/metadata/semantic-types.md)
  - [Formatting defaults](./data-modeling/metadata/formatting.md)
  - [Working with JSON](./data-modeling/metadata/json-unfolding.md)
- Semantic layer
  - [Library](./data-modeling/semantic-layer/library.md)
  - [Published tables](./data-modeling/semantic-layer/published-tables.md)
  - [Metrics](./data-modeling/semantic-layer/metrics.md)
  - [Measures](./data-modeling/semantic-layer/measures.md)
  - [Segments](./data-modeling/semantic-layer/segments.md)
  - [Glossary](./data-modeling/semantic-layer/glossary.md)
  - [Git integration](./data-modeling/semantic-layer/git-integration.md)
  - [Worktrees](./data-modeling/semantic-layer/worktrees.md)
- Tools
  - [Schema viewer](./data-modeling/tools/schema-viewer.md)
  - [Dependency graph](./data-modeling/tools/graph.md)
  - [Replace data sources](./data-modeling/tools/replace-data-sources.md)
  - [Tests](./data-modeling/tools/tests.md)
- [Data actions](./data-modeling/data-actions.md)

### [AI](./ai/start.md)

- [Overview](./ai/start.md)
- Data apps
  - [Overview](./data-apps/start.md)
  - [Getting started](./data-apps/getting-started.md)
  - [Build a data app](./data-apps/build.md)
  - [Manage data apps](./data-apps/manage.md)
  - [Data app analytics](./monitor/data-app-analytics.md)
- Metabot
  - [Metabot](./ai/metabot.md)
  - [Research](./ai/research.md)
  - [Metabot in Slack](./ai/metabot-slack.md)
  - [Metabot context](./ai/configure-metabot-context.md)
  - [Customization](./ai/customization.md)
  - [System prompts](./ai/system-prompts.md)
- Agents
  - [MCP server](./ai/mcp.md)
  - [MCP tools](./ai/mcp-tools.md)
  - [Agent API](./ai/agent-api.md)
  - [Agent-driven development](./ai/agent-driven-development.md)
- Setup and governance
  - [Settings](./ai/settings.md)
  - [AI providers](./ai/providers.md)
  - [Usage controls](./ai/usage-controls.md)
  - [Usage auditing](./ai/usage-auditing.md)
  - [AI privacy](./ai/privacy.md)

### [Embedding](./embedding/start.md)

- [Overview](./embedding/introduction.md)
- Modular embedding
  - [Overview](./embedding/modular-embedding.md)
  - [Components](./embedding/components.md)
    - [Dashboard](./embedding/dashboard.md)
    - [Dashboard reference](./embedding/dashboard-reference.md)
    - [Chart](./embedding/chart.md)
    - [Query builder](./embedding/query-builder.md)
    - [Question reference](./embedding/question-reference.md)
    - [Collection browser](./embedding/browser.md)
    - [Browser reference](./embedding/browser-reference.md)
    - [AI chat](./embedding/ai-chat.md)
    - [Data app](./embedding/data-app.md)
  - [Filters and parameters](./embedding/parameters.md)
  - [Parameters reference](./embedding/parameters-reference.md)
  - [Config](./embedding/config.md)
  - [Config reference](./embedding/config-reference.md)
  - [Appearance](./embedding/appearance.md)
  - [Appearance reference](./embedding/appearance-reference.md)
  - [Custom visualizations](./embedding/custom-visualizations.md)
  - [Authentication](./embedding/authentication.md)
  - [Tenants](./embedding/tenants.md)
  - Modular embedding SDK
    - [Overview](./embedding/sdk/introduction.md)
    - [Quickstarts](./embedding/sdk/introduction.md#quickstarts)
    - [Plugins](./embedding/sdk/plugins.md)
    - [Actions](./embedding/sdk/actions.md)
    - [Loading and error states](./embedding/sdk/loading-and-errors.md)
    - [Testing](./embedding/sdk/testing.md)
    - Configuration
      - [Working with Next.js](./embedding/sdk/next-js.md)
      - [Versioning](./embedding/sdk/version.md)
    - [Upgrading](./embedding/sdk/upgrade.md)
    - [API](./embedding/sdk/api/index.html)
  - [Guest embedding](./embedding/guest-embedding.md)
  - [Translate embeds](./embedding/translations.md)
- Full app embedding
  - [Overview](./embedding/full-app-embedding.md)
  - [Quickstart](./embedding/full-app-embedding-quick-start-guide.md)
  - [Full app UI components](./embedding/full-app-ui-components.md)
- [Public links and embeds](./embedding/public-links.md)
- [Securing embeds](./embedding/securing-embeds.md)
- [AI agent resources](./embedding/ai-agent-resources.md)

### Administration

- [Installation](./installation-and-operation/start.md)
  - Installing Metabase
    - [Installation overview](./installation-and-operation/installing-metabase.md)
    - [Running the JAR file](./installation-and-operation/running-the-metabase-jar-file.md)
    - [Running in Docker](./installation-and-operation/running-metabase-on-docker.md)
    - [Other installation options](./installation-and-operation/installing-metabase.md#other-installation-options)
  - [Upgrading Metabase](./installation-and-operation/upgrading-metabase.md)
  - [Metabase application database](./installation-and-operation/configuring-application-database.md)
  - [Migrate to a production application database](./installation-and-operation/migrating-from-h2.md)
  - [Activate Pro/Enterprise features](./installation-and-operation/activating-the-enterprise-edition.md)
- Guides
  - [Metabase in production](./administration/guides/metabase-in-production.md)
  - [Metabase at scale](./administration/guides/metabase-at-scale.md)
  - [Making dashboards faster](./administration/guides/making-dashboards-faster.md)
  - [Metabase for data engineers](./administration/guides/data-engineering.md)
- [Connect data](./databases/start.md)
  - [Connecting a database](./databases/connecting.md)
  - [How Metabase works with your database](./databases/metabase-and-your-db.md)
  - Databases
    - [Database feature support](./databases/feature-support.md)
    - [Athena](./databases/connections/athena.md)
    - [Amazon RDS](./databases/connections/aws-rds.md)
    - [BigQuery](./databases/connections/bigquery.md)
    - [ClickHouse](./databases/connections/clickhouse.md)
    - [Databricks](./databases/connections/databricks.md)
    - [Druid](./databases/connections/druid.md)
    - [MariaDB](./databases/connections/mariadb.md)
    - [MongoDB](./databases/connections/mongodb.md)
    - [MotherDuck](./databases/connections/motherduck.md)
    - [MySQL](./databases/connections/mysql.md)
    - [Oracle](./databases/connections/oracle.md)
    - [PostgreSQL](./databases/connections/postgresql.md)
    - [Presto](./databases/connections/presto.md)
    - [Redshift](./databases/connections/redshift.md)
    - [Snowflake](./databases/connections/snowflake.md)
    - [SQL Server](./databases/connections/sql-server.md)
    - [SQLite](./databases/connections/sqlite.md)
    - [Spark SQL](./databases/connections/sparksql.md)
    - [Starburst](./databases/connections/starburst.md)
    - [Vertica](./databases/connections/vertica.md)
    - [Community drivers](./developers-guide/community-drivers.md)
  - Other data sources
    - [Metabase Cloud Storage](https://www.metabase.com/docs/latest/cloud/storage)
    - [Google Sheets](https://www.metabase.com/docs/latest/cloud/google-sheets)
    - [CSV uploads](./exploration-and-organization/uploads.md)
    - [Setting up data uploads](./databases/uploads.md)
  - [Database users, roles, and privileges](./databases/users-roles-privileges.md)
  - [Writable connection](./databases/writable-connection.md)
  - [Database routing](./databases/database-routing.md)
  - [Syncing and scanning databases](./databases/sync-scan.md)
  - [Encrypting your database connection](./databases/encrypting-details-at-rest.md)
  - [SSH tunneling](./databases/ssh-tunnel.md)
  - [SSL certificate](./databases/ssl-certificates.md)
  - [Edit data in tables](./databases/editable-tables.md)
- [Metabase Cloud](https://www.metabase.com/docs/latest/cloud/start)
  - [Overview](https://www.metabase.com/docs/latest/cloud/start)
  - [Cloud vs self-hosted](https://www.metabase.com/docs/latest/cloud/cloud-vs-self-hosting)
  - [Connect to your database](https://www.metabase.com/docs/latest/cloud/connecting-to-your-database)
  - [Custom domain](https://www.metabase.com/docs/latest/cloud/custom-domain)
  - [Cloud limitations](https://www.metabase.com/docs/latest/cloud/limitations)
  - [Change region](https://www.metabase.com/docs/latest/cloud/change-region)
  - [Metabase IP addresses](https://www.metabase.com/docs/latest/cloud/ip-addresses-to-whitelist)
  - [IP allowlist](https://www.metabase.com/docs/latest/cloud/ip-allowlist)
  - Migrate
    - [Self-hosted to Cloud](https://www.metabase.com/docs/latest/cloud/migrate/guide)
    - [Cloud to self-hosted](https://www.metabase.com/docs/latest/cloud/migrate/cloud-to-self-hosted)
    - [Heroku to Cloud](https://www.metabase.com/docs/latest/cloud/migrate/heroku)
- [Configuration](./configuring-metabase/start.md)
  - [General settings](./configuring-metabase/settings.md)
  - [Allowed domains](./configuring-metabase/domains.md)
  - [Caching query results](./configuring-metabase/caching.md)
  - Notification channels
    - [Set up email](./configuring-metabase/email.md)
    - [Set up Slack](./configuring-metabase/slack.md)
    - [Webhooks](./configuring-metabase/webhooks.md)
  - Appearance and localization
    - [Appearance](./configuring-metabase/appearance.md)
    - [Fonts](./configuring-metabase/fonts.md)
    - [Custom maps](./configuring-metabase/custom-maps.md)
    - [Languages and localization](./configuring-metabase/localization.md)
    - [Timezones](./configuring-metabase/timezones.md)
  - Server configuration
    - [Environment variables](./configuring-metabase/environment-variables.md)
    - [Configuration file](./configuring-metabase/config-file.md)
    - [Config file template](./configuring-metabase/config-template.md)
    - [Customizing the Metabase Jetty webserver](./configuring-metabase/customizing-jetty-webserver.md)
- [People and groups](./people-and-groups/start.md)
  - [Managing people and groups](./people-and-groups/managing.md)
  - [Account settings](./people-and-groups/account-settings.md)
- [Authentication](./authentication/start.md)
  - [Password complexity](./authentication/passwords.md)
  - [Session expiration](./authentication/session-expiration.md)
  - [Two-factor authentication](./authentication/two-factor-authentication.md)
  - [Google Sign-In](./authentication/google-sign-in.md)
  - [LDAP](./authentication/ldap.md)
  - [User provisioning](./authentication/user-provisioning.md)
  - [API keys](./authentication/api-keys.md)
  - [Paid SSO options](./authentication/start.md#sso-for-metabase-pro-and-enterprise-plans)
    - [JWT-based authentication](./authentication/jwt.md)
    - [SAML-based authentication](./authentication/saml.md)
    - [SAML with Auth0](./authentication/saml-auth0.md)
    - [SAML with Microsoft Entra ID](./authentication/saml-azure.md)
    - [SAML with Google](./authentication/saml-google.md)
    - [SAML with Keycloak](./authentication/saml-keycloak.md)
    - [SAML with Okta](./authentication/saml-okta.md)
    - [OIDC-based authentication](./authentication/oidc.md)
    - [OIDC with Keycloak](./authentication/oidc-keycloak.md)
- [Permissions](./permissions/start.md)
  - [Permissions introduction](./permissions/introduction.md)
  - [Data permissions](./permissions/data.md)
    - [Overview](./permissions/data.md)
    - [Comparison of isolation methods](./permissions/data-isolation-methods.md)
    - [Row and column security](./permissions/row-and-column-security.md)
    - [Row and column security examples](./permissions/row-and-column-security-examples.md)
    - [Impersonation](./permissions/impersonation.md)
  - [Collection permissions](./permissions/collections.md)
  - [Application permissions](./permissions/application.md)
  - [Snippets folder permissions](./permissions/snippets.md)
  - [Notification permissions](./permissions/notifications.md)
  - [Configuring permissions for embedding](./permissions/embedding.md)
- Security
  - [Security best practices for self-hosting](./security/security-best-practices-self-hosting.md)
  - [Security center](./security/security-center.md)
- [Operations](./installation-and-operation/start.md)
  - [Backing up Metabase](./installation-and-operation/backing-up-metabase-application-data.md)
  - [Development instances](./installation-and-operation/development-instance.md)
  - [Serialization](./installation-and-operation/serialization.md)
  - [Metabase representations](./installation-and-operation/representations.md)
  - [Commands](./installation-and-operation/commands.md)
- [Monitoring and auditing](./monitor/start.md)
  - [Overview](./monitor/start.md)
  - Content management
    - [Dependency diagnostics](./monitor/dependency-diagnostics.md)
    - [Content diagnostics](./monitor/content-diagnostics.md)
    - [Erroring questions](./monitor/erroring-questions.md)
    - [Alerts management](./monitor/alerts-management.md)
  - Logs and activity
    - [Tasks](./monitor/background-tasks.md)
    - [Jobs](./monitor/scheduled-jobs.md)
    - [Metabase logs](./monitor/application-logs.md)
    - [Model persistence log](./monitor/model-persistence-log.md)
    - [Session management](./monitor/session-management.md)
    - [API key usage](./monitor/api-key-usage.md)
  - AI auditing
    - [Usage stats and conversations](./ai/usage-auditing.md)
    - [CLI analytics](./monitor/cli-analytics.md)
    - [Data app analytics](./monitor/data-app-analytics.md)
  - [Observability with Prometheus](./monitor/observability-with-prometheus.md)
  - [Usage analytics](./monitor/usage-analytics.md)
  - [Usage analytics reference](./monitor/usage-analytics-reference.md)

### [Developers](./build/start.md)

- [Building with Metabase](./build/start.md)
- [API](./api.html)
  - [API reference](./api.html)
- [CLI](./installation-and-operation/metabase-cli.md)
  - [Metabase CLI](./installation-and-operation/metabase-cli.md)
  - [Command reference](./cli/start.md)
- [Agent-driven development](./ai/agent-driven-development.md)
- [Contributing to Metabase](./developers-guide/start.md)

### [Troubleshooting](./troubleshooting-guide/index.md)

- [Overview](./troubleshooting-guide/index.md)
- Getting diagnostic info
  - [Download diagnostic info](./troubleshooting-guide/diagnostic-info.md)
  - [Create a HAR file](./troubleshooting-guide/create-har-file.md)
  - [Profiling your Metabase](./troubleshooting-guide/profiling-metabase.md)
  - [Reading the server logs](./troubleshooting-guide/server-logs.md)
- Installation
  - [Memory and JVM issues](./troubleshooting-guide/running.md)
  - [Running Metabase on Docker](./troubleshooting-guide/docker.md)
  - [Using or migrating from H2](./troubleshooting-guide/loading-from-h2.md)
- Authentication
  - [People can't log in](./troubleshooting-guide/cant-log-in.md)
  - [LDAP](./troubleshooting-guide/ldap.md)
  - [SAML](./troubleshooting-guide/saml.md)
- Permissions
  - [Permissions aren't working](./troubleshooting-guide/permissions.md)
  - [Data permissions](./troubleshooting-guide/data-permissions.md)
  - [Row and column security](./troubleshooting-guide/row-and-column-security.md)
- Databases
  - [Can't connect to a database](./troubleshooting-guide/db-connection.md)
  - [Can't see tables](./troubleshooting-guide/cant-see-tables.md)
  - [Syncs, scans, and fingerprinting](./troubleshooting-guide/sync-fingerprint-scan.md)
  - [Slow database](./troubleshooting-guide/db-performance.md)
  - [Connection or query timeouts](./troubleshooting-guide/timeout.md)
  - [BigQuery and Google Drive](./troubleshooting-guide/bigquery-drive.md)
- Questions and dashboards
  - [Can't save question or dashboard](./troubleshooting-guide/proxies.md)
  - [Can't view or edit](./troubleshooting-guide/cant-view-or-edit.md)
  - [Visualizations are wrong](./troubleshooting-guide/visualization.md)
  - [Slow dashboards](./troubleshooting-guide/my-dashboard-is-slow.md)
  - [SQL questions](./troubleshooting-guide/sql.md)
  - [Dates and times are wrong](./troubleshooting-guide/timezones.md)
  - [Filters](./troubleshooting-guide/filters.md)
  - [Linked filters](./troubleshooting-guide/linked-filters.md)
  - [Models](./troubleshooting-guide/models.md)
- Email and alerts
  - [Metabase isn't sending email](./troubleshooting-guide/cant-send-email.md)
  - [Notifications](./troubleshooting-guide/notifications.md)
- Errors and bugs
  - [Error messages](./troubleshooting-guide/error-message.md)
  - [Known bugs and limitations](./troubleshooting-guide/known-issues.md)
  - [Filing a bug report](./troubleshooting-guide/bugs.md)
  - [Requesting new features](./troubleshooting-guide/requesting-new-features.md)

### [Other resources](./other-resources/start.md)

- [Overview](./other-resources/start.md)
- [Billing](https://www.metabase.com/how-billing-works)
  - [How billing works](https://www.metabase.com/how-billing-works)
  - [Accounts and billing](https://www.metabase.com/docs/latest/cloud/accounts-and-billing)
- [Pro and Enterprise features](https://www.metabase.com/paid-features)
- [Accessibility](./other-resources/accessibility.md)
- [Supported browsers](./other-resources/supported-browsers.md)
- [Privacy](./other-resources/privacy.md)
- [About the anonymous usage data we collect](./other-resources/information-collection.md)

## Getting help

### Troubleshooting

- [Troubleshooting guides](troubleshooting-guide/index.md)
- [Metabase forum](https://discourse.metabase.com/)
- [Application logs](./monitor/application-logs.md)

### Tutorials and guides

[Learn Metabase](https://www.metabase.com/learn) has a ton of articles on how to use Metabase, data best practices, and more.

## More resources

### [Discussion](https://discourse.metabase.com)

Share and connect with other Metabasers.

### [Community stories](https://www.metabase.com/community)

Practical advice from our community.

### [Metabase blog](https://www.metabase.com/blog)

News, updates, and ideas.

### [Customers](https://www.metabase.com/case-studies)

Real companies, real data, real stories.

### [Metabase Twitter](https://twitter.com/metabase)

We tweet stuff.

### [Source code repository on GitHub](https://github.com/metabase/metabase)

Follow us on GitHub.

### [List of releases](https://github.com/metabase/metabase/releases)

A list of all Metabase releases, including both the Enterprise Edition and the Open Source Edition.

### [Developers guide](./developers-guide/start.md)

Contribute to the Metabase open source project!

### [Data and Business Intelligence Glossary](https://www.metabase.com/glossary)

Data jargon explained.

### [Metabase Experts](https://www.metabase.com/partners)

If you’d like more technical resources to set up your data stack with Metabase, connect with a [Metabase Expert](https://www.metabase.com/partners).

<!-- bump 2 -->
