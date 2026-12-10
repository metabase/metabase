import fetchMock from "fetch-mock";

import type { SdkOutdatedReactHost } from "metabase-types/api";

import { setupUserKeyValueEndpoints } from "./user-key-value";

export function setupSdkOutdatedReactHostsEndpoint(
  hosts: SdkOutdatedReactHost[],
) {
  fetchMock.get("path:/api/embedding-sdk/react-18-hosts", hosts);
}

/** For specs that render the admin app: its React version notice, not dismissed, with no host apps to list. */
export function setupSdkReactVersionNoticeEndpoints() {
  setupSdkOutdatedReactHostsEndpoint([]);
  setupUserKeyValueEndpoints({
    namespace: "user_acknowledgement",
    key: "sdk-react-19-2-notice",
    value: false,
  });
}
