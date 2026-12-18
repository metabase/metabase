import * as sdkExports from "@metabase/embedding-sdk-react";
import * as dataAppExports from "@metabase/embedding-sdk-react/data-app";
import {
  DataAppDevProvider,
  DevToolbar,
  createDataAppSandbox,
  installDiagnosticsReporter,
  sdkCallCapture,
  devDiagnostics,
  instanceConnectionCheck,
} from "@metabase/embedding-sdk-react/data-app-dev";
import * as React from "react";
import * as ReactDOM from "react-dom";
import * as ReactDOMClient from "react-dom/client";
import { createRoot } from "react-dom/client";
import * as ReactDOMServer from "react-dom/server";
import * as ReactJsxDevRuntime from "react/jsx-dev-runtime";
import * as ReactJsxRuntime from "react/jsx-runtime";
import {
  allowedActions,
  allowedHosts,
  appSlug,
  buildIdHeader,
  bundleUrl,
  diagnosticsChangedEvent,
  instanceUrl,
  rebuiltEvent,
  sdkVersion,
} from "virtual:metabase-data-app-dev-config";

import { DATA_APP_PROVIDER_PROP_KEYS } from "metabase-enterprise/data-apps/sandbox/types";
// The same baseline reset the production iframe loads (`iframe-vendors.ts`), so the
// dev preview matches production. style-loader injects it at runtime.
import "metabase-enterprise/data-apps/sandbox/iframe-baseline.css";

// The dev server relays the instance's `/api/` and `/app/` and adds the API key
// there, so the key never reaches this page. The SDK still needs a key to use
// API-key auth: the dev server drops this one and sends its own.
const authConfig = {
  metabaseInstanceUrl: window.location.origin,
  apiKey: "set-by-the-dev-server",
};

devDiagnostics.install();

instanceConnectionCheck.install({ metabaseUrl: instanceUrl, sdkVersion });

sdkCallCapture.install();

const hot = import.meta.hot;

const subscribeToDiagnostics = hot
  ? (onChange: () => void) => {
      hot.on(diagnosticsChangedEvent, onChange);

      return () => hot.off(diagnosticsChangedEvent, onChange);
    }
  : undefined;

const toolbarRoot = document.createElement("div");

document.body.appendChild(toolbarRoot);
createRoot(toolbarRoot).render(
  <DevToolbar subscribe={subscribeToDiagnostics} />,
);

const root = document.getElementById("root");

if (!root) {
  throw new Error("#root not found");
}

const appRoot = createRoot(root);

const sandboxPromise = createDataAppSandbox({
  label: "dev",
  targetWindow: window,
  allowedHosts,
  onBlocked: devDiagnostics.recordSandboxBlocked,
  endowments: {
    React,
    reactDom: ReactDOM,
    reactDomClient: ReactDOMClient,
    reactDomServer: ReactDOMServer,
    reactJsxRuntime: ReactJsxRuntime,
    reactJsxDevRuntime: ReactJsxDevRuntime,
    sdkExports,
    dataAppExports,
  },
});

async function loadAndRender() {
  const sandbox = await sandboxPromise;
  const res = await fetch(bundleUrl, { cache: "no-store" });

  if (!res.ok) {
    throw new Error(
      `Failed to load the data-app bundle: ${res.status} ${res.statusText}.`,
    );
  }

  const code = await res.text();

  // From here on, everything the app reports belongs to this bundle generation.
  // Without the stamp a reader can't tell a live failure from one an earlier,
  // half-finished edit left in the dev server's buffer.
  devDiagnostics.setBuildId(Number(res.headers.get(buildIdHeader)));

  const { component: Component, providerProps } = sandbox.evaluate(code)();

  const rawProviderProps = providerProps ?? {};
  const safeProviderProps = Object.fromEntries(
    DATA_APP_PROVIDER_PROP_KEYS.filter((key) => key in rawProviderProps).map(
      (key) => [key, rawProviderProps[key]],
    ),
  );

  appRoot.render(
    <DataAppDevProvider
      appSlug={appSlug}
      runnableActions={allowedActions}
      authConfig={authConfig}
      {...safeProviderProps}
    >
      <Component />
    </DataAppDevProvider>,
  );
}

loadAndRender().catch((error) => {
  console.error(error);
});

installDiagnosticsReporter();

if (hot) {
  hot.on(rebuiltEvent, () => {
    loadAndRender().catch((error) => {
      console.error(error);
    });
  });
}
