---
title: Dev instances
summary: Run a Metabase dev instance in the background with `./bin/mage dev-instance`, one per worktree, with its own ports, databases, and logs.
---

# Dev instances

`./bin/mage dev-instance` runs a Metabase backend and frontend for your worktree in the background. Each worktree gets one instance, with its own ports, its own database containers, and its own log files, so instances in different worktrees can run at the same time.

For a first look at the code, [`bun run dev`](./devenv.md#quick-start) is still the quickest start. Use a dev instance when you want Metabase to keep running after you close the terminal, when you work in several worktrees, or when you need an application database or a data warehouse in a container.

## Start a dev instance

```sh
./bin/mage dev-instance up
```

The first start in a fresh worktree installs the frontend dependencies and compiles the ClojureScript code, which takes minutes. You don't need to run `bun install` first.

With no options, `up` starts the Open Source edition with an H2 application database, a frontend that reloads the page when you edit it, and no containers. Before `up` starts a component, it waits until every component that this one comes after is ready. The backend, for example, comes after the application database, so `up` starts it once a database in a container accepts connections. `up` doesn't wait for a component that it starts nothing after, so it returns before Metabase answers requests. To get your terminal back only once everything is ready, add `--wait`:

```sh
./bin/mage dev-instance up --wait
```

With or without `--wait`, `up` waits at most 300 seconds for one component to become ready, then fails and leaves the component running. To allow more time, add `--timeout` with a number of seconds.

`up` never asks a question, so it behaves the same in a script as in a terminal.

To find the instance's address, run `status`.

## See what's running

```sh
./bin/mage dev-instance status
```

`status` lists every component of the instance, whether each one is running and ready, its ports, and the path of its log. An instance is built from components: the backend, the frontend, the application database, and each service you add are all components. Below the components, `status` lists every process that belongs to the instance, which are the processes that `stop` would kill.

```text
app-db       stopped
backend      running  ready  log=/path/to/metabase/local/dev-instance/backend.log  port=3000  nrepl-port=50605  url=http://localhost:3000
frontend     running  ready  log=/path/to/metabase/local/dev-instance/frontend.log  mode=hot  port=8080
mise         stopped
...
Processes of the instance:
  1468396  /path/to/java -XX:-OmitStackTraceInFastThrow ...
  1469433  rspack-node
```

For a script or an agent, print the same thing as JSON:

```sh
./bin/mage dev-instance status --json
```

To read a component's log, name the component:

```sh
./bin/mage dev-instance logs backend
```

`logs` prints the last 200 lines. Use `--tail` to change the number of lines, and `-f` to keep printing as the log grows:

```sh
./bin/mage dev-instance logs backend -f
```

The backend's and the frontend's logs are files in `local/dev-instance/`, so you can also open them directly. A component's log starts over each time the component starts. For a container, `logs` prints the container's output.

## Restart one component

```sh
./bin/mage dev-instance restart backend
```

`restart` stops and starts one component with the saved options, and leaves the others running. It takes `--wait` like `up` does.

## `stop` keeps your data, `down` removes it

To stop the instance and come back to it later:

```sh
./bin/mage dev-instance stop
```

`stop` kills the instance's processes and stops its containers. It keeps the containers and their data, the H2 database, the logs, and your saved options, so the next `up` picks up where you left off.

To remove the instance:

```sh
./bin/mage dev-instance down
```

> **`down` deletes the instance's databases.** It removes the containers with their data, and the `local/dev-instance/` directory, which holds the H2 application database, the logs, and your saved options.

After `down`, the next `up` starts from the defaults again.

Both commands find the processes and the containers by the instance's identity, a name made from the worktree's directory name and a hash of its path, not from the files in `local/dev-instance/`. They still work when that directory has been deleted.

## Choose what the instance runs

You choose the edition, the application database, and the rest with options to `up`. `up` saves most options in `local/dev-instance/options.edn`, so you give an option once. On the next run, `up` prints the options it took from the last run:

```text
Options from the last run: --app-db postgres:17 --with mysql:oldest
```

When you run `up` on a running instance, it restarts only the components whose settings changed, and reports the others as `unchanged`.

To see every option, run:

```sh
./bin/mage dev-instance -h
```

Every command acts on the instance of the worktree you run it in. To run the task of one checkout on another worktree, for example one whose branch doesn't have the task, put `--root PATH` before the command: `./bin/mage dev-instance --root ../other-worktree status`.

### Edition and license token

```sh
./bin/mage dev-instance up --edition ee --token all-features
```

`--edition` is `oss` (the default) or `ee`. Both the backend and the frontend follow it.

`--token` picks the license token of an `ee` instance. The default, `none`, runs the Enterprise Edition without a license. For each other kind, `up` reads the token from an environment variable in the shell where you run it:

| `--token`         | Environment variable          |
| ----------------- | ----------------------------- |
| `all-features`    | `MBDEV_ALL_FEATURES_TOKEN`    |
| `starter-cloud`   | `MBDEV_STARTER_CLOUD_TOKEN`   |
| `pro-cloud`       | `MBDEV_PRO_CLOUD_TOKEN`       |
| `pro-self-hosted` | `MBDEV_PRO_SELF_HOSTED_TOKEN` |

If the variable isn't set, `up` fails before it starts anything, and names the variable. `up` saves the kind of token, not the token, so the variable has to be set each time you run `up` or `restart`. The token is in `local/dev-instance/env.sh`, which only you can read. When the [`mise` component](#give-every-shell-the-instances-environment-with-mise) is on, the block that `up` writes into `mise.local.toml` holds the token too.

### Skip the setup wizard with a config file

```sh
./bin/mage dev-instance up --config-file local/config.yml
```

`--config-file` starts the backend with a [Metabase config file](https://www.metabase.com/docs/latest/configuring-metabase/config-file), which can create users and set settings. A relative path is relative to the worktree, and the file has to exist. Metabase only loads a config file in the Enterprise Edition with a license token that includes config files, so combine this option with `--edition ee` and a `--token`.

To stop using a saved config file, run `up --config-file none`.

### Application database

```sh
./bin/mage dev-instance up --app-db postgres:17
```

`--app-db` is `h2` (the default), or `postgres`, `mysql`, or `mariadb`. For anything but `h2`, the instance runs the database in a Docker container of its own, and the backend starts once the database accepts connections. You need Docker for this.

### Warehouses and other services

To run more containers next to the instance, add `--with` once for each:

```sh
./bin/mage dev-instance up --app-db postgres:17 --with mysql:oldest
```

`--with` takes `postgres`, `mysql`, `mariadb`, `mongo`, `clickhouse`, `ldap`, or `maildev`. An instance that uses PostgreSQL as its application database and `--with postgres` gets two containers.

The instance starts these containers, and doesn't connect Metabase to them. To add one as a database in Metabase, use `localhost`, the port that `status` shows, and these credentials:

| Service            | Username   | Password        | Database        |
| ------------------ | ---------- | --------------- | --------------- |
| `postgres`         | `metabase` | `password`      | `metabase`      |
| `mysql`, `mariadb` | `root`     | (none)          | `metabase_test` |
| `mongo`            | `metabase` | `metasample123` |                 |
| `clickhouse`       | `metabase` | `metasample123` |                 |
| `ldap`             | `admin`    | `adminpassword` |                 |

The containers listen on `127.0.0.1` only.

`--with` is saved, so the services come back on the next `up`. A later `--with` adds to the saved services, and doesn't replace them: after the command above, `up --with mongo` runs both MySQL and MongoDB, and leaves the MySQL container as it is. A `--with` for a service that's already saved replaces that one entry, for example to give it a version.

| Option           | What it does                                                                                  | Saved |
| ---------------- | --------------------------------------------------------------------------------------------- | ----- |
| `--with NAME`    | Adds `NAME` to the saved services, or replaces the saved entry for `NAME`.                    | Yes   |
| `--remove NAME`  | Takes `NAME` off the saved services. It's an error if `NAME` isn't among them.                | Yes   |
| `--with none`    | Takes every service off. `--with none --with mongo` takes every service off, then adds Mongo. | Yes   |
| `--without NAME` | Skips `NAME` for this run only. The next plain `up` starts it again.                          | No    |

`--remove` and `--with none` stop the containers of the services they take off. They keep the containers and their data until `down` removes them.

`--with` and `--remove` also turn on and off the components that are off by default, like [`mise`](#give-every-shell-the-instances-environment-with-mise).

### Versions

A database takes a version after a colon: `postgres:17`, `mysql:oldest`, `mysql:latest`. The version is a tag of the database's Docker image, or one of the words `oldest` and `latest`. Without a version, you get `latest`.

For PostgreSQL, MySQL, MariaDB, and MongoDB, `oldest` and `latest` mean the oldest and the newest version that's still supported, which `up` looks up at [endoflife.date](https://endoflife.date) when it creates the container. If the newest version has no Docker image yet, `latest` is the newest version that has one, and `up` says which. The container then keeps that version, so a later `up` doesn't move you to a newer server.

`options.edn` keeps the word you gave, like `mysql:oldest`. The version that the word stood for is recorded on the container, and `status` shows it.

When Docker has to download an image, `up` prints a line that says so, because the download can take a while.

`up` refuses to change the version or the engine of a container that exists, because the change deletes the container's data:

```text
Could not configure app-db: app-db has a postgres 17 container, and this run asks for postgres:18. up does not change a container that exists. To change it, run ./bin/mage dev-instance down first, which removes the instance's containers and data.
```

To make the change, run `down`, then `up` with every option you want, because `down` also deletes the saved options:

```sh
./bin/mage dev-instance down
./bin/mage dev-instance up --app-db postgres:18
```

> **`down` deletes all the instance's databases**, not only the one you change.

### Frontend mode

```sh
./bin/mage dev-instance up --frontend-mode disk
```

`--frontend-mode` is `hot` or `disk`:

- **`hot`** (the default): A dev server on a port of the instance serves the frontend and reloads the page after an edit. The page loads its scripts from `localhost`, so it only works in a browser on the same machine.
- **`disk`**: The frontend is built to disk and rebuilt after an edit, and the backend serves it. Refresh the page to see an edit. Use this mode when the browser runs on another machine. That browser also has to reach the backend, which listens on `127.0.0.1` only: run a reverse proxy on the instance's machine, or have a [component](./dev-instance-components.md#give-an-instance-a-public-url) set `MB_JETTY_HOST`.

### Run without the frontend or the backend

To run only the backend, for example because you run the frontend build yourself:

```sh
./bin/mage dev-instance up --no-frontend
```

`--no-backend` does the same for the backend, and `--without` skips any component by name. None of these is saved: the next plain `up` starts the component again. Skipping or bringing back the frontend in `hot` mode also restarts the backend, because the backend is told the dev server's port.

## Ports

Each instance has a slot, a number from 0 to 99 that `up` derives from the worktree's path. Every port of the instance is a base port plus the slot, so two instances in different slots don't share a port. In slot 7, the backend is on 3007.

The backend listens on `127.0.0.1` only. A [component](./dev-instance-components.md) can set `MB_JETTY_HOST` to change that.

| Port                             | Base  |
| -------------------------------- | ----- |
| Backend                          | 3000  |
| Backend nREPL                    | 50605 |
| Frontend dev server (`hot` mode) | 8080  |
| Application database container   | 15432 |
| `postgres`                       | 25432 |
| `mysql`                          | 13306 |
| `mariadb`                        | 14306 |
| `mongo`                          | 37017 |
| `clickhouse` HTTP                | 18123 |
| `clickhouse` native              | 19000 |
| `ldap`                           | 11389 |
| `maildev` SMTP                   | 11025 |
| `maildev` web UI                 | 11180 |

Before `up` starts anything, it checks that the ports it needs are free. If one is taken, `up` fails with one message that lists the ports in use. To move the instance, or to pin it to ports you know, pick the slot yourself:

```sh
./bin/mage dev-instance up --slot 7
```

The slot is saved. `up` refuses to move a container that exists to another port. To move it, run `down` first, which removes the instance's containers and data.

## Where the instance keeps its files

The task keeps an instance's files in `local/dev-instance/` in the worktree, which Git ignores:

| File                          | What it holds                                                                  |
| ----------------------------- | ------------------------------------------------------------------------------ |
| `options.edn`                 | The options you gave to `up`.                                                  |
| `settings.edn`, `state.edn`   | What the last `up` worked out and started. `up` uses them to see what changed. |
| `env.sh`                      | The instance's environment, in a form a shell can source.                      |
| `backend.log`, `frontend.log` | The output of the backend and the frontend.                                    |
| `h2/`                         | The H2 application database.                                                   |

The data of a database container is inside the container, not in this directory.

Outside this directory, the backend writes its nREPL port to `.nrepl-port` in the worktree, and `stop` removes that file. The frontend build writes where it always does, under `resources/frontend_client/`.

## Run a command against the instance

The instance's environment variables, like `MB_JETTY_PORT` and `MB_DB_CONNECTION_URI`, are given only to the instance's own processes. Other commands in the worktree, tests included, don't see them and don't connect to the instance by accident.

To run one command with the instance's environment on purpose, source `local/dev-instance/env.sh` in a subshell:

```sh
(. local/dev-instance/env.sh && curl "http://localhost:$MB_JETTY_PORT/api/health")
```

`up` and `restart` rewrite `env.sh`. It holds the license token when the instance has one.

The instance's processes also don't inherit Metabase settings from your shell: variables that start with `MB_` in the shell where you run `up` don't reach the backend.

### Give every shell the instance's environment with mise

The task doesn't touch `mise.local.toml` unless you turn on the `mise` component, which is off by default:

```sh
./bin/mage dev-instance up --with mise
```

With `mise` on, `up` writes the instance's environment into the `[env]` table of `mise.local.toml` in the worktree, between two marker comments, and leaves the file's other lines alone. [mise](https://mise.jdx.dev) then sets those variables in every shell in the worktree. That includes the shells where you run tests, so tests connect to the instance's port and application database. The file holds the license token while the instance has one.

`stop` and `down` remove the lines again, even when `local/dev-instance/` has been deleted. So does `up --remove mise`. They delete the file only if `up` created it and nothing else is left in it.

`up` refuses to write to a `mise.local.toml` that already sets one of the instance's variables in `[env]` outside those markers. Remove those lines, or run without the `mise` component.

## Limit the instance's memory

An instance has no memory limit unless you set one:

```sh
./bin/mage dev-instance up --memory-limit 8G
```

The size is a number of bytes, or a number with `K`, `M`, `G`, or `T`. On Linux with a systemd user session, the limit covers all the instance's processes together, and the kernel kills a process that takes the instance over the limit. Everywhere else, the limit is only the maximum heap size of the backend's JVM, and `up` says so. Containers aren't covered in either case.

The limit is saved. To remove it, run:

```sh
./bin/mage dev-instance up --memory-limit none
```

## What the task guarantees about processes

The task stops what it started, enforced by the kernel on Linux with systemd and best effort elsewhere, and it never touches processes it didn't start.

- **On Linux with a systemd user session**, each instance runs in its own systemd slice. The kernel tracks every process started in the slice and every descendant, so no process can leave the instance, and `stop` and `down` kill all of them. This needs systemd 254 or newer; with an older systemd the task uses the mechanism below.
- **Everywhere else**, which includes macOS and Linux without a systemd user session, each process starts in its own process group with an environment variable that names the instance. `stop` and `down` kill every process that still carries the variable. A descendant that replaces its environment and leaves its process group escapes, so here the guarantee is best effort.

Processes in a slice carry the variable too, and `stop`, `down`, and `status` look in both places. So they find an instance's processes when the systemd user session wasn't reachable for the `up` and is for the `stop`, or the other way round.

The task never finds processes by their working directory or their command line. A REPL, a test run, or a `bun run dev` that you started yourself in the same worktree isn't listed by `status`, and isn't killed by `stop` or `down`.

`stop` sends each process a SIGTERM, and a SIGKILL if the process is still running 10 seconds later.

Dev instances have only been run on Linux. macOS support is untested. Windows outside WSL isn't supported.

## Write your own components

To add machine-specific behavior to your instances, or to set options that apply in every worktree, see [Dev instance components](./dev-instance-components.md), which covers writing your own components and the `~/.config/metabase-dev/` directory.
