---
title: Dev instance components
summary: Write your own components for `./bin/mage dev-instance`, and set the options you always use, in `~/.config/metabase-dev/`.
---

# Dev instance components

A dev instance, which you run with [`./bin/mage dev-instance`](./dev-instance.md), is built from components: the backend, the frontend, and each container are components. You can add your own components to every instance you run, without changing the repository. Use a component for what only your machine needs, like publishing a reverse-proxy route for the instance, or reading a license token from a secret store.

Your components, and the options you always use, live in your user directory: `$XDG_CONFIG_HOME/metabase-dev/`, or `~/.config/metabase-dev/` when `XDG_CONFIG_HOME` isn't set. If the directory doesn't exist, `dev-instance` works as it does without one.

## List your components and default options in `config.edn`

`config.edn` in your user directory is a map with two keys, both optional:

```clojure
{:components ["proxy_route.clj"]
 :options    ["--edition" "ee" "--token" "all-features" "--memory-limit" "8G"]}
```

- `:components`: The component files to use for every instance, as paths relative to the user directory. A file that isn't listed isn't loaded.
- `:options`: Command-line arguments, written as you'd type them, one string per word. They're your defaults for the options that `up` saves.

An option on the command line overrides a default option. So does an option that an instance has saved from an earlier `up`. `--with` is the exception: an instance runs your default `--with` values together with its saved ones. To take one of your defaults off a single instance, run `up --remove NAME` there, which the instance saves. `--with none` takes all of them off.

| Option           | What it does to one instance                                                              | Saved |
| ---------------- | ----------------------------------------------------------------------------------------- | ----- |
| `--with NAME`    | Adds `NAME` to the instance's saved values, or replaces the saved entry for `NAME`.       | Yes   |
| `--remove NAME`  | Takes `NAME` off, whether the instance saved it or it's one of your defaults.             | Yes   |
| `--with none`    | Takes every value off, your defaults included. A `--with` after it adds to an empty list. | Yes   |
| `--without NAME` | Skips the component `NAME` for this run only.                                             | No    |

When `up` uses a default option from `config.edn`, it prints a line that says so:

```text
Options from /home/you/.config/metabase-dev/config.edn: --memory-limit 8G
```

Options that apply to one run, like `--wait`, `--without`, and `--no-frontend`, can't be default options. Neither can `--remove`, which changes what one instance has saved.

`./bin/mage dev-instance --help` prints the path of the `config.edn` it reads, and lists your components with the built-in ones.

## Write a component file

A component file is a Babashka Clojure file. The value of its last form is the component: a map of the functions that `dev-instance` calls. The last form can also be a vector of component maps, for a file that holds several components.

`dev-instance` loads the file into its own process, so the file's `ns` form can require the task's namespaces. Give each file its own namespace name.

This file publishes the instance at a public URL, with two components. The first only configures the instance: it tells the backend its site URL, and switches the frontend to the mode that works from another machine. It comes before the backend and the frontend, which read those settings. The second keeps a route file that names the backend's port. It comes after the backend, so `up` writes the route once the backend is ready, and `stop` removes the route before it stops the backend. Components for a real reverse proxy have the same shape, and write the proxy's own route format.

```clojure
(ns metabase-dev.proxy-route
  "Publishes the instance at a public URL: tells the backend its site URL, and keeps a route file that names
  the backend's port for as long as the instance runs."
  (:require
   [babashka.fs :as fs]
   [mage.dev-instance.ports :as ports]))

;; The routes directory is beside this file. *file* is this file's path only while the file loads.
(def routes-dir (str (fs/path (fs/parent *file*) "routes")))

(defn site-url [settings]
  (str "https://" (fs/file-name (:root settings)) ".dev.example.com"))

(defn backend-port [settings]
  (or (:jetty (ports/claimed settings "backend"))
      (ports/port settings :jetty)))

(defn route-file [settings]
  (fs/path routes-dir (str (:identity settings) ".route")))

;; The value of the file: two components.
[{:name      "proxy-settings"
  ;; Configure before the backend and the frontend read the settings.
  :before    ["backend" "frontend"]
  :configure (fn [settings]
               (-> settings
                   (assoc-in [:env "MB_SITE_URL"] (site-url settings))
                   ;; A browser on another machine can't load scripts from the hot-reload dev server.
                   (assoc :frontend-mode :disk)))}
 {:name       "proxy-route"
  ;; Start once the backend is ready, and stop before the backend stops.
  :after      ["backend"]
  :start      (fn [{:keys [settings]}]
                (fs/create-dirs routes-dir)
                (spit (str (route-file settings))
                      (str (site-url settings) " -> http://localhost:" (backend-port settings) "\n"))
                nil)
  :stop       (fn [{:keys [settings]}]
                (fs/delete-if-exists (route-file settings)))
  :status     (fn [{:keys [settings]}]
                {:state (if (fs/exists? (route-file settings)) :running :stopped)
                 :url   (site-url settings)
                 :route (str (route-file settings))})
  ;; Rewrite the route only when what it says changes.
  :restart-on (fn [settings]
                [(site-url settings) (backend-port settings)])}]
```

With this file listed in `config.edn`, `./bin/mage dev-instance status` shows `proxy-route` beside the built-in components. It doesn't show `proxy-settings`, which only configures the instance:

```text
backend       running  ready  log=/home/you/metabase/local/dev-instance/backend.log  port=3042  nrepl-port=50647  url=http://localhost:3042
frontend      running  ready  log=/home/you/metabase/local/dev-instance/frontend.log  mode=disk
proxy-route   running  ready  url=https://my-worktree.dev.example.com  route=/home/you/.config/metabase-dev/routes/my-worktree-5e0a155f.route
```

## Skip a component for one run

To start an instance without one of your components, name the component with `--without`:

```sh
./bin/mage dev-instance up --without proxy-route
```

`up` stops the component if it's running, and restarts the components whose settings the component had changed. So `--without proxy-settings` restarts the backend and the frontend without the public URL. The next `up` without the flag uses the component again.

## Keys of a component map

Only `:name` is required.

- `:name`: A string that no other component has. It's the name in `status`, `logs`, `restart`, and `--without`.
- `:after`: Names of the components this one comes after. Each has to be the name of a component. A name whose component is off for the run is ignored.
- `:before`: Names of the components that come after this one. `:before ["backend"]` means what `:after` with this component's name would mean on the backend.
- `:default?`: `false` for a component that's off unless you pass `--with NAME` or `--with NAME:VERSION`. The component reads its version from `(:with (:options settings))`. The default is `true`.
- `:on?`: `(fn [options] boolean)`. Decides from the options whether the component is on, in place of `:default?` and `--with`. `--without NAME` still turns the component off.
- `:off-message`: A string. The error that `restart NAME` gives when `:on?` has turned the component off. Name the option that turns it on.
- `:options`: [`clojure.tools.cli`](https://github.com/clojure/tools.cli) option specs to add to the command line. The values are in `(:options settings)`, keyed as `tools.cli` keys them: `--route-host` is `:route-host`. `up` saves them. A `:default` in a spec applies when the option is neither given nor saved.
- `:configure`: `(fn [settings] settings)`. Returns the settings with this component's changes.
- `:start`: `(fn [ctx] state)`. Starts the component and returns without waiting for it. `state` is EDN data or `nil`.
- `:stop`: `(fn [ctx])`. Stops the component. It has to succeed when the component isn't running.
- `:status`: `(fn [ctx] {:state :running, ...})`. `:state` is `:running` or `:stopped`. `status` prints the other keys. Without it, the component is running from its start until `stop`, `down`, or the `up` that turns the component off.
- `:ready?`: `(fn [ctx] boolean)`. Returns `false` for "not yet", and throws when the component can no longer become ready. Without it, a component is ready as soon as it has started.
- `:restart-on`: `(fn [settings] value)`. A rerun of `up` restarts a running component when this value differs from the value at the component's last start. Without it, the component restarts on any change to the settings. The value is saved in `local/dev-instance/state.edn`, so it has to be EDN data. The settings it gets have a fingerprint in place of each value of `:secret-env`.
- `:logs`: `(fn [ctx {:keys [line-count follow?]}])`. Prints the component's log for `logs NAME`. Without it, `logs` prints `local/dev-instance/NAME.log`.

`ctx` is a map with `:settings`, and `:state`, which is what this component's `:start` last returned. `:stop` also gets `:down?`, which is `true` when `down` is removing the instance.

A component with none of `:start`, `:stop`, and `:status` only configures the instance. `up` runs its configure step, and that's all: `status` doesn't list it, `up` and `stop` print no line for it, and `restart` refuses it.

To report a failure, throw an exception from any of the functions. `dev-instance` shows the exception's message.

## Settings are one map that every component shares

`dev-instance` puts these keys in the settings before the first configure step:

- `:root`: The worktree.
- `:dir`: `local/dev-instance/` in the worktree, for the files of the instance. `down` deletes it.
- `:identity`: The name of the worktree's directory plus a hash of its path. Use it to name what your component creates, so that two worktrees never share it.
- `:options`: The options of the run: those on the command line, over the saved ones, over your default options, over the defaults that the option specs declare.
- `:edition`: `"oss"` or `"ee"`.

A configure step adds keys, or changes the keys below that the built-in components read. Settings are saved as EDN, so keep functions and other objects out of them.

### `:env`

The environment of the instance's processes: a map of variable name to value, both strings. The backend sets `MB_JETTY_PORT` and `NREPL_PORT` itself. It keeps any other value that an earlier configure step has set.

### `:secret-env`

The same, for values that are secrets. `dev-instance` keeps them out of its error messages and out of the files it writes, except `local/dev-instance/env.sh` and, when the `mise` component is on, the block that it writes into `mise.local.toml`. Don't print them from your component.

### `:frontend-mode`

`:hot` or `:disk`. A value that your component sets wins over the `--frontend-mode` option.

### `:ports`

The ports that each component listens on, as a map of component name to a map of label to port. Before `up` stops or starts anything, it checks that the ports of the components it's about to start are free. It doesn't check a port that a running component already holds. Read another component's ports with `(mage.dev-instance.ports/claimed settings "backend")`, which returns a map like `{:jetty 3042, :nrepl 50647}`. A component claims its ports in its configure step, so a component that configures before the backend reads the backend's ports in `:start`, or works out the port with `(mage.dev-instance.ports/port settings :jetty)`.

### `:containment`

`{:memory-limit "8G"}` limits the memory of the whole instance. The `--memory-limit` option sets it, and a configure step can set it too. The value is a number of bytes, or a string like `"8G"`.

## Namespaces a component file can require

- `mage.dev-instance.ports`: `port` gives the instance's port of a kind, `claim` records the ports your component listens on so that `up` checks they're free, and `claimed` reads the ports of any component.
- `mage.dev-instance.process`: `start!` runs a command as a process of the instance, with the instance's environment and a log file. `stop!` and `members` kill and list a component's processes. `component` builds a whole component from a command.
- `mage.dev-instance.edition`: `token-kind` says which license token the instance needs, and `supply-token` supplies its secret.

`stop` and `down` kill every process that was started with `mage.dev-instance.process/start!`, whatever the process does. A process that your component starts another way isn't covered, so `:stop` has to stop it.

## Order components with `:after` and `:before`

`up` runs the configure step of every component that's on, in order, before it starts anything. Then it starts the components in the same order. `stop` and `down` stop them in the reverse order.

`:after ["backend"]` puts your component after the backend. Its configure step sees what the backend's configure step added, and its `:start` runs once the backend's `:ready?` returns true, which is when the backend answers `/api/health`. That wait fails after 300 seconds, or the number that `--timeout` gives.

`:before ["backend" "frontend"]` puts your component before both. Use `:before` when a built-in component has to read what your configure step sets. The backend and the frontend then start once your component's `:ready?` returns true.

When you run `up` on a running instance, it leaves a component alone if the component's `:status` says `:running` and its `:restart-on` value is the saved one. It stops and starts a running component whose value differs, starts a component that isn't running, and stops a running component that's now off. Restarting one component doesn't restart the components that come after it. So a component that has to follow another component's setting includes that setting in its own `:restart-on` value, as `proxy-route` does with the backend's port.

The order of configure steps and the order of starts are the same order. So when one part of your setup has to configure before the backend and another part has to start once the backend is ready, write two components, as the example does: one that only configures, with `:before ["backend"]`, and one with `:after ["backend"]`. Both can be in one file.

## Give an instance a public URL

To run an instance behind a reverse proxy, a configure step sets some of these, in a component with `:before ["backend" "frontend"]`:

- `MB_SITE_URL` in `:env`: The public URL. The backend uses it as its site URL.
- `:frontend-mode :disk`: In hot-reload mode, the page loads its scripts from `localhost`, which only works in a browser on the machine that runs the instance. In disk mode, the backend serves the scripts.
- `MB_JETTY_HOST` in `:env`: The address the backend listens on. Set it to `0.0.0.0` when the proxy connects from another machine or from a container.
- `MB_TEST_CUSTOM_DOMAINS` in `:env`: Only if you keep hot-reload mode behind the proxy. It's the public hostname, which the dev server otherwise refuses.

The proxy sends requests to the backend's port, `(:jetty (mage.dev-instance.ports/claimed settings "backend"))`.

## Supply a license token from a secret store

By default, an EE instance reads its license token from an environment variable. A component can supply the token from somewhere else, in its configure step:

```clojure
(ns metabase-dev.token
  (:require
   [babashka.process :as p]
   [clojure.string :as str]
   [mage.dev-instance.edition :as edition]))

{:name      "token"
 :configure (fn [settings]
              (if-let [kind (edition/token-kind settings)]
                (edition/supply-token settings (str/trim (:out (p/sh "pass" "show" (str "metabase/" kind)))))
                settings))}
```

`token-kind` is the value of `--token`, like `"all-features"`, or `nil` when the instance needs no token. This component only configures the instance. It needs no `:before`: `dev-instance` reads the token after the last configure step.

## Find what the component started without the saved files

`stop`, `down`, and `status` don't run configure steps. They pass the settings that the last `up` saved. When those files are gone, `ctx` has only `:root`, `:dir`, `:identity`, and an empty `:options`, and `:state` is `nil`. `stop` and `down` also call `:stop` on components that are off or already stopped.

So write `:stop` and `:status` to work from `:identity` alone, as the example does with its route file's name.

## If a component file is broken

`dev-instance` loads your component files for every subcommand. When `config.edn` can't be read, or a listed file is missing, fails to load, or doesn't end in a component map or a vector of them, `up`, `restart`, `status`, and `logs` stop with one error that names the file, before they start anything:

```text
Could not load the component file /home/you/.config/metabase-dev/proxy_route.clj: Unable to resolve symbol: fs/exits?
```

`stop` and `down` go on with the components that loaded, so a broken file never keeps you from stopping an instance. They kill the instance's processes, stop or remove its containers, and then fail with the same error. The `:stop` of a component in the broken file doesn't run, so what that component started outside the instance's processes and containers, like a route file, is still there. Fix the file, or remove it from `:components`, and run the command again.

`--help` still prints, with the components that loaded, and the error below them.

## Add a component to the repository

A component that other developers or tools need ships in the repository. Put its component file in `mage/src/mage/dev_instance/components/`. The file follows the same contract as a file in your user directory, and `dev-instance` loads every `.clj` file in that directory.

A repository component is off unless you turn it on by name, and the choice is saved like any other `--with` value:

```sh
./bin/mage dev-instance up --with autobot
```

`autobot` is the only repository component. An autobot session turns it on, together with `mise`, to get the bots' directories under `.bot/`, the Playwright paths, and the Linear API key.
