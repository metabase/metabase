---
title: Setting up Metabase
summary: Walk through first-time setup. Create your admin account, connect a database, activate your license, and set your usage preferences.
redirect_from:
  - /docs/latest/setting-up-metabase
  - /docs/latest/configuring-metabase/setting-up-metabase
---

# Setting up Metabase

## Install Metabase

If you don't have Metabase yet, you'll need to install it first. The easiest way to get going is [Metabase Cloud](https://www.metabase.com/cloud), where we run Metabase for you. If you'd rather host Metabase yourself, you can run it with Docker or as a JAR file. See [Installing Metabase](../installation-and-operation/installing-metabase.md) for all your options.

Once Metabase is installed, start it up for the first time and you’ll see this screen:

![Welcome Screen](https://cdn.metabase.com/docs/5c930e90ea6a5494df59d469d0e3ba00849bb346a2c972235c9dc798259643ae/WelcomeScreen.png?w=2876&h=1584)

Go ahead and click **Let’s get started**.

## Setting up an admin account

The first thing you'll need to do is set up an admin account. The account you create when you first install Metabase is an admin account by default — handy! If you've installed Metabase on a production server, you should be careful to remember the password for this account since it will be used to add other users, connect to databases, set up email, and more. You can also create additional admin accounts later.

For now, let's just create an account for ourselves to explore Metabase. Type in your info, and when you’re ready to continue, click the **Next** button.

![Account Setup](https://cdn.metabase.com/docs/03e04064b99cbb10665526ee0b462e3db4a9f60709f0f9e4b16167686374a7d1/AccountSetup.png?w=2874&h=1568)

## What will you use Metabase for?

Let us know your plans with Metabase so that we can best guide you.

![What will you use Metabase for?](https://cdn.metabase.com/docs/cdfe51e25a2d950ffbe3c646cf896944a00c10e57bc5ef7d69c98f06e29c4160/what-will-you-use-metabase-for.png?w=1710&h=978)

- Self-service analytics for my own company
- Embedding analytics into my application
- A bit of both
- Not sure yet

Don't worry about picking the wrong option. If you say you're interested in embedding, Metabase will display a card about embedding when you (the admin) first log in to your instance. On Pro and Enterprise plans, Metabase displays the embedding setup guide instead. Just a little convenience thing, that's all.

## Gathering your database info

At this point you’ll need to gather some information about the database you want to use with Metabase. We won’t be able to connect to your database without it, but if you’d like to deal with all of this later, that’s okay: just click **I’ll add my data later**. Metabase comes with a [Sample Database](https://www.metabase.com/glossary/sample-database) that you can play around with to get a feel for how Metabase works.

If you’re ready to connect, here’s what you’ll need:

- The **hostname** of the server where your database lives
- The **port** the database server uses
- The **database name**
- The **username** you use for the database
- The **password** you use for the database

If you don't have this information handy, the person responsible for administering the database should have it.

## Connect to your database

Now that you have your database info you can connect to your database. Sweet, sweet data at last. Just go ahead and put your info into this form and click **Next**.

![Add database form](https://cdn.metabase.com/docs/9b73d0a859b6b1b3cf7ac1d2260ccbc9502d621e4e7277d04dc7a8352f304340/AddDatabaseInfo.png?w=2870&h=1586)

For more on connecting to databases, see [Adding and managing databases](../databases/connecting.md).

## Activate your license

If you're self-hosting Metabase on the [Pro](https://www.metabase.com/product/pro) or [Enterprise](https://www.metabase.com/product/enterprise) plan, Metabase will prompt you for your license. This step is just a convenience. You don't need to enter your license here; you can [activate your license](../installation-and-operation/activating-the-enterprise-edition.md) at any time. Just know that all of your Pro and Enterprise features won't work until you've activated your license.

If you're running Pro on [Metabase Cloud](https://www.metabase.com/cloud), we'll handle this step for you. Your Pro features should already be available.

## Usage data preferences

One last quick thing that you’ll have to decide is if it’s okay for us to collect some anonymous info about how you use the product — it helps us make Metabase better. Like the box says:

- Metabase never collects anything about your data or question results.
- All collection is completely anonymous.
- Collection can be turned off at any point in your admin settings.

![Usage data preferences](https://cdn.metabase.com/docs/2485d26cd029221c8deaef09a74babb76e2f2c66aff4ddee9cb1c4e06a108948/UsageData.png?w=2872&h=1580)

If you’re ready to start using Metabase, go ahead and click **Next**.

## Staying in touch

At this point you are all set and ready to use Metabase. Since we like keeping in touch with our friends we made it easy to sign up for our newsletter (infrequent emails) with a single click!

![Metabase Newsletter](https://cdn.metabase.com/docs/99bc76d155a7954a64714eb681f419d1700f5bf0264302142a256210fb1eb3e3/NewsletterSignup.png?w=2872&h=1578)

Once you're done here simply follow the link to **Take me to Metabase**. And if you decided to skip the newsletter sign-up, it's cool, we still like you :)

## Connect an AI provider

If you click **Set up AI**, Metabase walks you through [connecting an AI provider](../ai/settings.md).

The providers you set up here power Metabase's built-in AI features. The [MCP server](../ai/mcp.md#turn-the-mcp-server-on-or-off) doesn't use them; your MCP client brings its own model.

## Getting started with Metabase

For a tutorial on getting up and running with questions and dashboards, head over to [Getting started](./start.md).

---

If you’d like more technical resources to set up your data stack with Metabase, connect with a [Metabase Expert](https://www.metabase.com/partners){:target="\_blank"}.
