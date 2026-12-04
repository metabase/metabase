import fetchMock from "fetch-mock";

import type { HttpRequestEnv, HttpRequestSecret } from "metabase-types/api";

export function setupHttpRequestSecretsEndpoint(secrets: HttpRequestSecret[]) {
  fetchMock.get("path:/api/http-request/secret", secrets);
}

export function setupHttpRequestEnvsEndpoint(envs: HttpRequestEnv[]) {
  fetchMock.get("path:/api/http-request/env", envs);
}
