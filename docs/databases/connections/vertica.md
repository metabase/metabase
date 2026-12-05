---
title: Working with Vertica in Metabase
summary: On self-hosted Metabase Open Source, add the Vertica JDBC driver yourself, because licensing restrictions keep Metabase from bundling it. Metabase Cloud, Pro, and Enterprise include the driver.
redirect_from:
  - /docs/latest/administration-guide/databases/vertica
---

# Working with Vertica in Metabase

Starting in v0.20.0, Metabase provides a driver for connecting to Vertica databases. Under the hood, Metabase uses Vertica's JDBC driver;
due to licensing restrictions, we can't include it as part of Metabase. Luckily, downloading it yourself and making it available to Metabase
is straightforward and only takes a few minutes.

## Downloading the Vertica JDBC Driver JAR

You can download the JDBC driver from [Vertica's JDBC driver downloads page](https://vertica.com/download/vertica/client-drivers/).
Head to this page, log in to your account, accept the license agreement, and download `vertica-jdbc-8.0.0-0.jar` (for Vertica DB version 8.0)
or whatever driver version most closely matches the version of Vertica you're running.

It's important to make sure you use the correct version of the JDBC driver; version
8.0 of the driver won't work with Vertica version 7.2; version 7.2 of the driver won't work with Vertica version 7.1, and so forth. If in doubt,
consult Vertica's documentation to find the correct version of the JDBC driver for your version of Vertica.

## Adding the Vertica JDBC Driver JAR to the Metabase Plugins Directory

Metabase will automatically make the Vertica driver available if it finds the Vertica JDBC driver JAR in the Metabase plugins directory when it starts up.
All you need to do is create the directory, move the JAR you just downloaded into it, and restart Metabase.

### When running from a JAR

By default, the plugins directory is called `plugins`, and lives in the same directory as the Metabase JAR. To use a different directory, set the [`MB_PLUGINS_DIR`](../../configuring-metabase/environment-variables.md#mb_plugins_dir) environment variable.

For example, if you're running Metabase from a directory called `/app/`, you should move the Vertica JDBC driver JAR to `/app/plugins/`:

```txt
# example directory structure for running Metabase with Vertica support
/app/metabase.jar
/app/plugins/vertica-jdbc-8.0.0-0.jar
```

### When running from Docker

The process for adding plugins when running via Docker is similar, but you'll need to mount the `plugins` directory. Refer to instructions [here](../../installation-and-operation/running-metabase-on-docker.md#adding-external-dependencies-or-plugins) for more details.

## Additional JDBC connection string options

You can append options to the connection string that Metabase uses to connect to your database.

Metabase refuses some options that it considers unsafe, like options that make the driver load a Java class or write files on the Metabase server. Metabase refuses the options if they contain any of these words, in an option's name or its value. The match ignores letter case and the characters `_`, `.`, `-`, and `+`, so `socketFactory` also matches `socketFactoryClass` and `socket_factory`:

`socketFactory`, `sslfactory`, `hostnameverifier`, `sslpasswordcallback`, `xmlFactoryFactory`, `loggerFile`, `queryInterceptors`, `dnsResolver`, `OAuthJsonConfig`, `LogPath`

Metabase won't save a connection with one of these options, and shows an error like `Potentially dangerous keys in additional options`. If a saved connection already has one of these options, Metabase can't connect to the database. To fix the connection, remove the option from this field and save.

## Writable connection

Set up an additional connection used for write operations. See [Writable connections](../writable-connection.md).

## Danger zone

See [Danger zone](../danger-zone.md).
