import fs from "node:fs";
import path from "node:path";

import { type Plugin, loadEnv } from "vite";

import { dropInstanceOrigin } from "../config/dev-instance-relay";
import { toInstanceQuery } from "../config/instance-query";
import { readManifest } from "../config/read-manifest";
import { validateDataAppManifest } from "../config/validate-manifest";
import { DATA_APP_REBUILT_EVENT } from "../constants/bundle";
import { DATA_APP_DIAGNOSTICS_CHANGED_EVENT } from "../constants/diagnostics-channel";
import { DATA_APP_MB_API_KEY_ENV, DATA_APP_MB_URL_ENV } from "../constants/env";
import {
  DATA_APP_COLLECTIONS_DIRECTORY,
  DATA_APP_MANIFEST_FILE_NAME,
} from "../constants/paths";

import { createAppBundle } from "./app-bundle";
import { DiagnosticsStore } from "./diagnostics-store";
import { getAppBundleMiddleware } from "./middlewares/app-bundle-middleware";
import { getDiagnosticsEndpointMiddleware } from "./middlewares/diagnostics-endpoint-middleware";
import { getIndexHtmlMiddleware } from "./middlewares/index-html-middleware";
import { getResourceMiddleware } from "./middlewares/resource-middleware";
import { isEntityFile } from "./repository-resource";
import {
  loadDataAppVirtualModule,
  resolveDataAppVirtualId,
} from "./virtual-modules";

const BUNDLED_DIRECTORY = "src";

const isBundledFile = (root: string, file: string) => {
  const [topDirectory] = path.relative(root, file).split(path.sep);

  return topDirectory === BUNDLED_DIRECTORY;
};

export function dataAppSandboxDevPlugin(
  appSlug: string,
  allowedHosts: string[],
): Plugin {
  const diagnostics = new DiagnosticsStore();
  let instanceUrl: string | null = null;
  let apiKey: string | undefined;

  return {
    name: "metabase-data-app-dev",
    apply: "serve",

    configResolved: (config) => {
      const env = loadEnv(config.mode, config.envDir, "");

      instanceUrl = env[DATA_APP_MB_URL_ENV] || null;
      apiKey = env[DATA_APP_MB_API_KEY_ENV];
    },

    resolveId: (id) => resolveDataAppVirtualId(id),

    load: (id) =>
      loadDataAppVirtualModule(id, {
        appSlug,
        allowedHosts: dropInstanceOrigin(allowedHosts, instanceUrl),
        instanceUrl,
      }),

    async configureServer(server) {
      const { root, envDir, mode } = server.config;

      const bundle = createAppBundle({
        root,
        envDir,
        mode,
        onError: (message) => server.config.logger.error(message),
      });

      const collectionsPath = path.join(
        envDir || root,
        DATA_APP_COLLECTIONS_DIRECTORY,
      );

      if (fs.existsSync(collectionsPath)) {
        server.watcher.add(collectionsPath);
      }

      server.middlewares.use(getAppBundleMiddleware(bundle));
      server.middlewares.use(
        getResourceMiddleware({
          collectionsPath,
          getAppCollection: () => readManifest(root)?.manifest.collection,
          toInstanceQuery: (query) =>
            toInstanceQuery({ instanceUrl, apiKey, query }),
        }),
      );
      server.middlewares.use(
        getDiagnosticsEndpointMiddleware({
          store: diagnostics,
          getManifest: () => validateDataAppManifest(root, allowedHosts),
          getClients: () => server.ws.clients.size,
          getLastRebuildAt: () => bundle.lastRebuildAt,
          getBuildId: () => bundle.buildId,
          notifyChanged: () =>
            server.ws.send({
              type: "custom",
              event: DATA_APP_DIAGNOSTICS_CHANGED_EVENT,
            }),
        }),
      );

      server.watcher.on("all", async (_event, file) => {
        if (path.basename(file) === DATA_APP_MANIFEST_FILE_NAME) {
          server.ws.send({
            type: "custom",
            event: DATA_APP_DIAGNOSTICS_CHANGED_EVENT,
          });

          return;
        }

        if (isEntityFile(collectionsPath, file)) {
          server.ws.send({ type: "custom", event: DATA_APP_REBUILT_EVENT });

          return;
        }

        if (isBundledFile(root, file) && (await bundle.rebuild())) {
          server.ws.send({ type: "custom", event: DATA_APP_REBUILT_EVENT });
        }
      });

      await bundle.rebuild();

      return () => {
        server.middlewares.use(getIndexHtmlMiddleware(server));
      };
    },
  };
}
