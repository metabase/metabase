import { P } from "ts-pattern";
import { t } from "ttag";

import type { BaseEntityId } from "metabase-types/api";

export const DATA_APP_ERROR_MESSAGE_TYPE = "metabase.data-app.error" as const;

export type DataAppBundleErrorMessage = {
  type: typeof DATA_APP_ERROR_MESSAGE_TYPE;
  /** True when the app is enabled but its bundle hasn't synced yet (a 404). */
  notReady: boolean;
  /** The real error message, pulled out of the (possibly opaque) thrown value. */
  message?: string;
  /** The error's stack, when one could be read. */
  stack?: string;
};

export const DATA_APP_READY_MESSAGE_TYPE = "metabase.data-app.ready" as const;

/**
 * How long to wait for the iframe to signal ready before assuming it failed to
 * load — blocked, unreachable, or hung — and showing an error instead of a
 * spinner that would otherwise never resolve.
 */
export const DATA_APP_LOAD_TIMEOUT_MS = 20_000;

/** `error-code` of the 409 the API returns for an app built for an older data app version. */
export const DATA_APP_OUTDATED_ERROR_CODE = "data-app-outdated";

export const getOutdatedDataAppMessage = (version: number) =>
  t`This app was built for version ${version} of data apps. Migrate it to the current version, then rebuild and sync it again.`;

/** `error-code` of the 409 the API returns for an app whose allowed actions name one it can't run. */
export const DATA_APP_ACTION_MISSING_ERROR_CODE = "data-app-action-missing";

/** The body of that 409. */
export const DATA_APP_ACTION_MISSING_ERROR_BODY_PATTERN = {
  "error-code": DATA_APP_ACTION_MISSING_ERROR_CODE,
  message: P.string,
};

export const getMissingActionsDataAppMessage = (
  entityIds: readonly BaseEntityId[],
) =>
  t`This app lists actions that don’t exist, were archived, or aren’t HTTP actions: ${entityIds.join(", ")}. Remove them from its allowed actions, in Data Studio or its data_app.yaml, or restore them.`;

/** iframe to host: "my listener is installed, send me a port". */
export const DATA_APP_BROKER_READY_MESSAGE_TYPE =
  "metabase.data-app.broker-ready";
/** host to iframe: the `BrokerInitMessage` that hands over the port. */
export const DATA_APP_BROKER_INIT_MESSAGE_TYPE =
  "metabase.data-app.broker-init";
/** iframe to host, cross-origin: the app's route changed (`path`, a pathname), for the host's URL mirror. */
export const DATA_APP_ROUTE_MESSAGE_TYPE = "metabase.data-app.route" as const;
