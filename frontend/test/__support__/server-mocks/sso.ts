import fetchMock from "fetch-mock";

import type { ErrorPayload } from "metabase/api/utils/errors";

type SetupSsoEndpointErrorOpts = {
  status?: number;
  body?: ErrorPayload;
};

export function setupSsoEndpointError({
  status = 500,
  body,
}: SetupSsoEndpointErrorOpts = {}) {
  fetchMock.post("path:/auth/sso", { status, body });
}
