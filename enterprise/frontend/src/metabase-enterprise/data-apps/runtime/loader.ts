import * as React from "react";
import * as ReactDOM from "react-dom";
import * as ReactDOMClient from "react-dom/client";
import * as ReactDOMServer from "react-dom/server";
import * as ReactJsxRuntime from "react/jsx-runtime";
import { P, isMatching, match } from "ts-pattern";
import { t } from "ttag";
import { pick } from "underscore";

import * as sdkExports from "embedding-sdk-package";
import * as dataAppExports from "embedding-sdk-package/data-app";
import { api } from "metabase/api/client";
import {
  NEAR_MEMBRANE_SANDBOX_HOST_URL,
  getSubpathSafeUrl,
} from "metabase/urls";
import { isDataAppBrokerMode } from "metabase-enterprise/data-apps/broker/iframe-broker";
import { DATA_APP_ACTION_MISSING_ERROR_CODE } from "metabase-enterprise/data-apps/constants";
import { createDataAppSandbox } from "metabase-enterprise/data-apps/sandbox/sandbox";
import {
  DATA_APP_PROVIDER_PROP_KEYS,
  type DataAppMetabaseProviderProps,
} from "metabase-enterprise/data-apps/sandbox/types";

export interface LoadedDataApp {
  component: React.ComponentType<Record<string, unknown>>;
  providerProps: DataAppMetabaseProviderProps;
}

/** Response carrying the bundle source plus the app's fetch/XHR allowlist. */
export interface FetchedDataAppBundle {
  code: string;
  /** Origins the sandboxed bundle may fetch/XHR (from `data_app.yaml`). */
  allowedHosts: string[];
  contentSecurityPolicy: string | null;
}

/**
 * Header the bundle endpoint sets with the app's `allowed_hosts` (JSON array).
 * Drives the sandbox's fetch/XHR allowlist — see `sandbox/allowed-hosts.ts`.
 */
// eslint-disable-next-line metabase/no-literal-metabase-strings -- HTTP response header name, not user-facing
const ALLOWED_HOSTS_HEADER = "X-Metabase-Data-App-Allowed-Hosts";

const CONTENT_SECURITY_POLICY_HEADER =
  // eslint-disable-next-line metabase/no-literal-metabase-strings -- HTTP response header name, not user-facing
  "X-Metabase-Data-App-Content-Security-Policy";

const parseAllowedHostsHeader = (res: Response): string[] => {
  const raw = res.headers.get(ALLOWED_HOSTS_HEADER);

  if (!raw) {
    return [];
  }

  try {
    const parsed: unknown = JSON.parse(raw);

    return Array.isArray(parsed)
      ? parsed.filter((h): h is string => typeof h === "string")
      : [];
  } catch {
    return [];
  }
};

const ACTION_MISSING_ERROR_BODY_PATTERN = {
  "error-code": DATA_APP_ACTION_MISSING_ERROR_CODE,
  message: P.string,
};

/** The server's message of a 409 for an app whose allowed actions name one it can't run. */
const readActionMissingMessage = async (
  res: Response,
): Promise<string | undefined> => {
  if (res.status !== 409) {
    return undefined;
  }

  try {
    const body: unknown = await res.json();

    return isMatching(ACTION_MISSING_ERROR_BODY_PATTERN, body)
      ? body.message
      : undefined;
  } catch {
    return undefined;
  }
};

/**
 * Error thrown when a data-app bundle can't be fetched. `status` carries the
 * HTTP status (when the request reached the server) so the UI can tell a
 * not-yet-synced app (404) apart from a genuine failure.
 */
export class DataAppBundleError extends Error {
  status?: number;

  constructor(message: string, status?: number) {
    super(message);

    this.name = "DataAppBundleError";
    this.status = status;
  }
}

/**
 * Fetch a data-app bundle's raw JS source plus its fetch/XHR allowlist. Called
 * from the iframe-top `DataAppIframeApp` after it reads the `:slug` from the
 * URL. Throws a [[DataAppBundleError]] on a transport failure or non-2xx
 * response.
 */
export const fetchDataAppBundleCode = async (
  slug: string,
  { embedded = false }: { embedded?: boolean } = {},
): Promise<FetchedDataAppBundle> => {
  let res: Response;
  try {
    // Use metabase/client fetch for SDK auth headers. On the isolated origin, the broker
    // carries this request (see `installDataAppFetchBroker`).
    res = await api.fetch({
      method: "GET",
      url: `/api/ee/apps/${encodeURIComponent(slug)}/bundle`,
      cache: "no-store",
    });
  } catch (e) {
    throw new DataAppBundleError(
      `Failed to reach the server for data-app bundle: ${
        e instanceof Error ? e.message : String(e)
      }`,
    );
  }

  if (!res.ok) {
    const actionMissingMessage = await readActionMissingMessage(res);
    const message = match({ embedded, status: res.status })
      .with(
        { embedded: true, status: 403 },
        () => t`You don't have access to this data app.`,
      )
      .with(
        { embedded: true, status: 404 },
        () =>
          t`Data app "${slug}" was not found or is disabled. Check the app slug in the path.`,
      )
      .otherwise(
        ({ status }) => t`Failed to fetch data app bundle: HTTP ${status}`,
      );

    throw new DataAppBundleError(actionMissingMessage ?? message, res.status);
  }

  return {
    code: await res.text(),
    allowedHosts: parseAllowedHostsHeader(res),
    contentSecurityPolicy: res.headers.get(CONTENT_SECURITY_POLICY_HEADER),
  };
};

/**
 * Build a Near Membrane sandbox bound to `targetWindow` and evaluate the
 * bundle inside it. With the iframe-top app architecture, `targetWindow` is
 * the iframe's own `window` — same realm as the React tree rendering the
 * factory's component, so no cross-document mounting.
 */
export const instantiateDataAppBundle = async (
  code: string,
  label: string,
  targetWindow: Window & typeof globalThis,
  allowedHosts: string[] = [],
): Promise<LoadedDataApp> => {
  const sandbox = await createDataAppSandbox({
    label,
    targetWindow,
    allowedHosts,
    // On the isolated origin there is no realm host, so Near-Membrane uses its default
    // `about:blank` realm; see the data-app `script-src` in `security.clj`.
    realmHostUrl: isDataAppBrokerMode()
      ? undefined
      : getSubpathSafeUrl(NEAR_MEMBRANE_SANDBOX_HOST_URL),
    endowments: {
      React,
      reactDom: ReactDOM,
      reactDomClient: ReactDOMClient,
      reactDomServer: ReactDOMServer,
      reactJsxRuntime: ReactJsxRuntime,
      sdkExports,
      dataAppExports,
    },
  });
  const factory = sandbox.evaluate(code);

  const def = factory();

  if (!def || typeof def.component !== "function") {
    throw new Error(
      "Factory return value is missing a `component` function (expected { component, providerProps? })",
    );
  }

  const providerProps = pick(
    def.providerProps ?? {},
    ...DATA_APP_PROVIDER_PROP_KEYS,
  );

  return { component: def.component, providerProps };
};
