---
title: Running Metabase on Docker
summary: Run Metabase with the official Docker image, from a quick local start to a production setup.
redirect_from:
  - /docs/latest/operations-guide/running-metabase-on-docker
---

# Running Metabase on Docker

> To get fast, reliable, and secure deployment with none of the work or hidden costs that come with self-hosting, check out [Metabase Cloud](https://www.metabase.com/cloud).

Metabase provides an official Docker image via Docker Hub that can be used for deployments on any system that is running Docker.

If you're trying to upgrade your Metabase version on Docker, check out these [upgrading instructions](upgrading-metabase.md).

## Open Source quick start

Use this quick start to run the Open Source version of Metabase locally. See below for instructions on [running Metabase in production](#production-installation).

Assuming you have [Docker](https://www.docker.com/) installed and running, pull the image of a Metabase release. Each release has a fixed tag: its version number with `v0.` in front. To find the newest release of each version, check out [version support](https://www.metabase.com/version-support). Use a fixed tag rather than `latest`: `latest` moves to each new major version, so pulling `latest` can upgrade your Metabase to a new major version.

```
docker pull metabase/metabase:v0.{{ page.latest_release }}
```

Then start the Metabase container:

```
docker run -d -p 3000:3000 --name metabase metabase/metabase:v0.{{ page.latest_release }}
```

This will launch a Metabase server on port 3000 by default.

Optional: to view the logs as your Open Source Metabase initializes, run:

```
docker logs -f metabase
```

Once startup completes, you can access your Open Source Metabase at `http://localhost:3000`.

To run your Open Source Metabase on a different port, say port 12345:

```
docker run -d -p 12345:3000 --name metabase metabase/metabase:v0.{{ page.latest_release }}
```

## Pro or Enterprise quick start

Use this quick start if you have a [license token](../installation-and-operation/activating-the-enterprise-edition.md) for a [Pro or Enterprise version](https://www.metabase.com/pricing) of Metabase, and you want to run Metabase locally. See below for instructions on [running Metabase in production](#production-installation).

Assuming you have [Docker](https://www.docker.com/) installed and running, pull the image of a Metabase release. Pro and Enterprise tags start with `v1.` rather than `v0.`. To find the newest release of each version, check out [version support](https://www.metabase.com/version-support). Use a fixed tag rather than `latest`: `latest` moves to each new major version, so pulling `latest` can upgrade your Metabase to a new major version.

```
docker pull metabase/metabase-enterprise:v1.{{ page.latest_release }}
```

Then start the Metabase container:

```
docker run -d -p 3000:3000 --name metabase metabase/metabase-enterprise:v1.{{ page.latest_release }}
```

This will launch a Metabase server on port 3000 by default.

Optional: to view the logs as Metabase initializes, run:

```
docker logs -f metabase
```

Once startup completes, you can access your Pro or Enterprise Metabase at `http://localhost:3000`.

To run your Pro or Enterprise Metabase on a different port, say port 12345:

```
docker run -d -p 12345:3000 --name metabase metabase/metabase-enterprise:v1.{{ page.latest_release }}
```

## Production installation

Metabase ships with an embedded H2 database that uses the file system to store its own application data. Meaning, if you remove the container, you'll lose your Metabase application data (your questions, dashboards, collections, and so on).

If you want to run Metabase in production, you'll need to store your application data in a [production-ready database](./migrating-from-h2.md#supported-databases-for-storing-your-metabase-application-data).

Once you've provisioned a database, like Postgres, for Metabase to use to store its application data, all you need to do is provide Metabase with the connection information and credentials so Metabase can connect to it.

### Running Docker in production

Let's say you set up a Postgres database by running:

```
createdb metabaseappdb
```

No need to add any tables; Metabase will create those on startup. And let's assume that database is accessible via `my-database-host:5432` with username `name` and password `password`.

Here's an example Docker command that tells Metabase to use that database:

```
docker run -d -p 3000:3000 \
  -e "MB_DB_TYPE=postgres" \
  -e "MB_DB_DBNAME=metabaseappdb" \
  -e "MB_DB_PORT=5432" \
  -e "MB_DB_USER=name" \
  -e "MB_DB_PASS=password" \
  -e "MB_DB_HOST=my-database-host" \
   --name metabase metabase/metabase:v0.{{ page.latest_release }}
```

Keep in mind that Metabase will be connecting from _within_ your Docker container, so make sure that either: a) you're using a fully qualified hostname, or b) that you've set a proper entry in your container's `/etc/hosts file`.

## Migrating to a production installation

If you've already been running Metabase with the default application database (H2), and want to use a production-ready application database without losing your app data (your questions, dashboards, etc), see [Migrating from H2 to a production database](migrating-from-h2.md).

## Example Docker compose YAML file

Here's an example `docker-compose.yml` file for running Metabase with a PostgreSQL database `metabaseappdb`:

> You can use this example file to run Metabase locally, like when you want to try out Metabase or set up a development instance. It's not meant for production. To run Metabase in production, check out our guide on [how to run Metabase in production](https://www.metabase.com/learn/metabase-basics/administration/administration-and-operation/metabase-in-production).

This example file runs the Open Source version of Metabase. To run a Pro or Enterprise version instead, change the Metabase image to `metabase/metabase-enterprise:v1.{{ page.latest_release }}`, and give Metabase your [license token](./activating-the-enterprise-edition.md), for example with the [`MB_PREMIUM_EMBEDDING_TOKEN` environment variable](../configuring-metabase/environment-variables.md#mb_premium_embedding_token).

```yml
services:
  metabase:
    image: metabase/metabase:v0.{{ page.latest_release }}
    container_name: metabase
    hostname: metabase
    volumes:
      - /dev/urandom:/dev/random:ro
    ports:
      - 3000:3000
    environment:
      MB_DB_TYPE: postgres
      MB_DB_DBNAME: metabaseappdb
      MB_DB_PORT: 5432
      MB_DB_USER: metabase
      MB_DB_PASS: mysecretpassword
      MB_DB_HOST: postgres
    networks:
      - metanet1
    healthcheck:
      test: curl --fail -I http://localhost:3000/api/health || exit 1
      interval: 15s
      timeout: 5s
      retries: 5
  postgres:
    image: postgres:16
    container_name: postgres
    hostname: postgres
    environment:
      POSTGRES_USER: metabase
      POSTGRES_DB: metabaseappdb
      POSTGRES_PASSWORD: mysecretpassword
    volumes:
      - ./pg_data:/var/lib/postgresql/data
    networks:
      - metanet1
networks:
  metanet1:
    driver: bridge
```

## Additional Docker maintenance and configuration

- [Customizing the Metabase Jetty server](#customizing-the-metabase-jetty-server)
- [Docker-specific environment variables](#docker-specific-environment-variables)
- [Setting the Java Timezone](#setting-the-java-timezone)
- [Copying the application database](#copying-the-application-database)
- [Mounting a mapped file storage volume](#mounting-a-mapped-file-storage-volume)
- [Getting your config back if you stopped your container](#getting-your-config-back-if-you-stopped-your-container)
- [Adding external dependencies or plugins](#adding-external-dependencies-or-plugins)
- [Running with a read-only root filesystem](#running-with-a-read-only-root-filesystem)
- [Use Docker Secrets to hide sensitive parameters](#use-docker-secrets-to-hide-sensitive-parameters)
- [Troubleshooting](#troubleshooting)
- [Continue to setup](#continue-to-setup)

### Customizing the Metabase Jetty server

You can use any of the custom settings from [Customizing the Metabase Jetty Webserver](../configuring-metabase/customizing-jetty-webserver.md) by setting environment variables in your Docker run command.

### Docker-specific environment variables

In addition to the standard custom settings there are two docker specific environment variables `MUID` and `MGID` which are used to set the user and group IDs used by metabase when running in a docker container. These settings make it possible to match file permissions when files, such as the application database, are shared between the host and the container.

Here's how to use a database file, owned by your account and stored in your home directory:

```
docker run -d -v ~/my-metabase-db:/metabase.db --name metabase -e MB_DB_FILE=/metabase.db -e MUID=$UID -e MGID=$GID -p 3000:3000 metabase/metabase:v0.{{ page.latest_release }}
```

### Setting the Java Timezone

It's best to set your Java timezone to match the timezone you'd like all your reports to come in. You can do this by simply specifying the `JAVA_TIMEZONE` environment variable which is picked up by the Metabase launch script. For example:

```
docker run -d -p 3000:3000 \
  -e "JAVA_TIMEZONE=US/Pacific" \
  --name metabase metabase/metabase:v0.{{ page.latest_release }}
```

### Copying the application database

The default location for the application database in the container is `/metabase.db/metabase.db.mv.db`. You can copy this directory out of the container using the following command (replacing `CONTAINER_ID` with the actual container ID or name, `metabase` if you named the container):

```
docker cp CONTAINER_ID:/metabase.db ./
```

The DB contents will be left in a directory named metabase.db.

### Mounting a mapped file storage volume

To persist your data outside of the container and make it available for use between container launches, we can mount a local file path inside our container.

```
docker run -d -p 3000:3000 \
  -v ~/metabase-data:/metabase-data \
  -e "MB_DB_FILE=/metabase-data/metabase.db" \
  --name metabase metabase/metabase:v0.{{ page.latest_release }}
```

When you launch your container, Metabase will use the database file ([`MB_DB_FILE`](../configuring-metabase/environment-variables.md#mb_db_file)) at `~/metabase-data/metabase.db` instead of its default location, and we are mounting that folder from our local filesystem into the container.

### Getting your config back if you stopped your container

If you've previously run and configured your Metabase using the local Database and then stopped the container, your data will still be there unless you deleted the container with the `docker rm` command. To recover your previous configuration:

#### 1. Find the stopped container using the `docker ps -a` command. It will look something like this:

```
docker ps -a | grep metabase
    ca072cd44a49        metabase/metabase        "/app/run_metabase.sh"   About an hour ago   Up About an hour          0.0.0.0:3000->3000/tcp   metabase
    02e4dff057d2        262aa3d0f714             "/app/run_metabase.sh"   23 hours ago        Exited (0) 23 hours ago                            pedantic_hypatia
    0d2170d4aa4a        262aa3d0f714             "/app/run_metabase.sh"   23 hours ago        Exited (0) 23 hours ago                            stoic_lumiere
```

Once you have identified the stopped container with your configuration in it, save the container ID from the left most column for the next step.

#### 2. Use `docker commit` to create a new custom docker image from the stopped container containing your configuration.

```
docker commit ca072cd44a49 mycompany/metabase-custom
sha256:9ff56186de4dd0b9bb2a37c977c3a4c9358647cde60a16f11f4c05bded1fe77a
```

#### 3. Run your new image using `docker run` to get up and running again.

```
docker run -d -p 3000:3000 --name metabase mycompany/metabase-custom
430bb02a37bb2471176e54ca323d0940c4e0ee210c3ab04262cb6576fe4ded6d
```

You should have your previously configured Metabase Installation back. If it's not the one you expected, try a different stopped container and repeat these steps.

### Adding external dependencies or plugins

To add external dependency JAR files, such as the Oracle or Vertica JDBC drivers or 3rd-party Metabase drivers, you'll need to:

- create a `plugins` directory in your host system, and
- bind that directory so it's available to Metabase as the path `/plugins` (using either `--mount` or `-v`/`--volume`).

For example, if you have a directory named `/path/to/plugins` on your host system, you can make its contents available to Metabase using the `--mount` option as follows:

```
docker run -d -p 3000:3000 \
  --mount type=bind,source=/path/to/plugins,destination=/plugins \
  --name metabase metabase/metabase:v0.{{ page.latest_release }}
```

Note that Metabase will use this directory to extract plugins bundled with the default Metabase distribution (such as drivers for various databases such as SQLite), thus it must be readable and writable by Docker.

### Running with a read-only root filesystem

Some deployments mount the container's root filesystem as read-only, for example with `docker run --read-only` or with `readOnlyRootFilesystem: true` in a Kubernetes `securityContext`. Metabase still needs to write to a few directories, so mount a writable volume on each of them.

| Path | Why Metabase writes there | When it needs to be writable |
| --- | --- | --- |
| `/plugins` | Metabase extracts the bundled database drivers and the sample database into the [plugins directory](../configuring-metabase/environment-variables.md#mb_plugins_dir), and loads any third-party drivers you add there. | Always, unless `/tmp` is writable. If `/plugins` isn't writable, Metabase logs a warning and uses the temporary directory instead. If neither is writable, Metabase fails to start. |
| `/tmp` | The JVM temporary directory (`java.io.tmpdir`). Metabase writes subscription and alert attachments here, XLSX exports use it, uploaded files are stored here while they're processed, and the SQLite driver unpacks its native library here. | Always. Metabase can start without it, but features fail later. For example, dashboard subscriptions can't be delivered, and queries against SQLite databases, including the sample database, fail. |
| The directory that holds the H2 application database file | When the container runs as a non-root user, the default application database is an H2 file named `metabase.db.mv.db` in the working directory, `/`. | Only if you use the default H2 application database. If you use a [production application database](./migrating-from-h2.md#supported-databases-for-storing-your-metabase-application-data) such as Postgres, Metabase doesn't write an application database file. |

You also need to run the container as a non-root user, for example with `--user 2000:2000` or `runAsUser: 2000`. When the container starts as root, the [startup script](https://github.com/metabase/metabase/blob/master/bin/docker/run_metabase.sh) creates the `metabase` user and group in `/etc/group` and `/etc/passwd`, creates the H2 database directory, and changes the permissions of the Metabase JAR. Those writes fail on a read-only root filesystem, and the container exits. When the container starts as a non-root user, the script skips those steps and starts Metabase directly as that user.

#### Docker example

This example runs Metabase with a read-only root filesystem as user 2000, with temporary filesystems mounted on `/plugins` and `/tmp`, and with a Postgres application database:

```
docker run -d -p 3000:3000 \
  --read-only \
  --user 2000:2000 \
  --tmpfs /plugins \
  --tmpfs /tmp \
  -e "MB_DB_TYPE=postgres" \
  -e "MB_DB_DBNAME=metabaseappdb" \
  -e "MB_DB_PORT=5432" \
  -e "MB_DB_USER=name" \
  -e "MB_DB_PASS=password" \
  -e "MB_DB_HOST=my-database-host" \
  --name metabase metabase/metabase:v0.{{ page.latest_release }}
```

If you add third-party drivers, or want the plugins directory to survive container restarts, mount a directory from the host on `/plugins` instead of a temporary filesystem. Make sure user 2000 can write to that directory.

If you use the default H2 application database, also mount a writable volume on the directory that holds the database file. For example, add `-v ~/metabase-data:/metabase-data` and `-e "MB_DB_FILE=/metabase-data/metabase.db"`, as in [Mounting a mapped file storage volume](#mounting-a-mapped-file-storage-volume). User 2000 must be able to write to that directory.

#### Kubernetes example

This container spec runs Metabase with a read-only root filesystem as user 2000, and mounts `emptyDir` volumes on `/plugins` and `/tmp`:

```yml
containers:
  - name: metabase
    image: metabase/metabase:v0.{{ page.latest_release }}
    securityContext:
      runAsNonRoot: true
      runAsUser: 2000
      runAsGroup: 2000
      readOnlyRootFilesystem: true
      allowPrivilegeEscalation: false
    env:
      - name: MB_DB_TYPE
        value: postgres
      - name: MB_DB_HOST
        value: my-database-host
      - name: MB_DB_PORT
        value: "5432"
      - name: MB_DB_DBNAME
        value: metabaseappdb
      - name: MB_DB_USER
        value: name
      - name: MB_DB_PASS
        value: password
    volumeMounts:
      - name: plugins
        mountPath: /plugins
      - name: tmp
        mountPath: /tmp
volumes:
  - name: plugins
    emptyDir: {}
  - name: tmp
    emptyDir: {}
```

If you use the default H2 application database, add another volume mounted on the directory that holds the database file, and point [`MB_DB_FILE`](../configuring-metabase/environment-variables.md#mb_db_file) at a file in that directory.

### Use Docker Secrets to hide sensitive parameters

In order to keep your connection parameters hidden from plain sight, you can use Docker Secrets to put all parameters in files so Docker can read and load them in memory before it starts the container.

Here is an example `docker-compose.yml` file to start a Metabase Docker container with secrets to connect to a PostgreSQL database.

In addition to this example yml file, you'll need to create two files:

- `db_user.txt`
- `db_password.txt`

These files should be in the same directory as the `docker-compose.yml`. Put the `db_user` in the `db_user.txt` file, and db_password in the `db_password.txt` file.

Notice the "\_FILE" on the environment variables that have a secret:

```yml
services:
  metabase:
    image: metabase/metabase:v0.{{ page.latest_release }}
    container_name: metabase
    hostname: metabase
    volumes:
      - /dev/urandom:/dev/random:ro
    ports:
      - 3000:3000
    environment:
      MB_DB_TYPE: postgres
      MB_DB_DBNAME: metabase
      MB_DB_PORT: 5432
      MB_DB_USER_FILE: /run/secrets/db_user
      MB_DB_PASS_FILE: /run/secrets/db_password
      MB_DB_HOST: postgres
    logging:
      driver: local
    networks:
      - metanet1
    secrets:
      - db_password
      - db_user
    healthcheck:
      test: curl --fail -I http://localhost:3000/api/health || exit 1
      interval: 15s
      timeout: 5s
      retries: 5
  postgres:
    image: postgres:latest
    container_name: postgres
    hostname: postgres
    environment:
      POSTGRES_USER_FILE: /run/secrets/db_user
      POSTGRES_DB: metabase
      POSTGRES_PASSWORD_FILE: /run/secrets/db_password
    networks:
      - metanet1
    secrets:
      - db_password
      - db_user
networks:
  metanet1:
    driver: bridge
secrets:
  db_password:
    file: db_password.txt
  db_user:
    file: db_user.txt
```

We currently support the following [environment variables](../configuring-metabase/environment-variables.md) to be used as secrets:

- [`MB_DB_USER`](../configuring-metabase/environment-variables.md#mb_db_user)
- [`MB_DB_PASS`](../configuring-metabase/environment-variables.md#mb_db_pass)
- [`MB_DB_CONNECTION_URI`](../configuring-metabase/environment-variables.md#mb_db_connection_uri)
- [`MB_EMAIL_SMTP_PASSWORD`](../configuring-metabase/environment-variables.md#mb_email_smtp_password)
- [`MB_EMAIL_SMTP_USERNAME`](../configuring-metabase/environment-variables.md#mb_email_smtp_username)
- [`MB_LDAP_PASSWORD`](../configuring-metabase/environment-variables.md#mb_ldap_password)
- [`MB_LDAP_BIND_DN`](../configuring-metabase/environment-variables.md#mb_ldap_bind_dn)

In order for the Metabase container to read the files and use the contents as a secret, the environment variable name needs to be appended with a "\_FILE" as explained above.

> This is an example file and is not meant to be used when running Metabase in a production environment. Please refer to our guide about [How to run Metabase in production](https://www.metabase.com/learn/metabase-basics/administration/administration-and-operation/metabase-in-production).

## Troubleshooting

See Running Metabase in the [Troubleshooting guide](../troubleshooting-guide/running.md).

## Continue to setup

Now that you've installed Metabase, it's time to [set it up and connect it to your database](../getting-started/setting-up-metabase.md).
