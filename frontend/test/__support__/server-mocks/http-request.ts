import fetchMock from "fetch-mock";

import type {
  HttpRequestEnv,
  HttpRequestSecret,
  StoredHttpRequestEnv,
  StoredHttpRequestSecret,
} from "metabase-types/api";

export function setupHttpRequestSecretsEndpoint(secrets: HttpRequestSecret[]) {
  fetchMock.get("path:/api/http-request/secret", secrets);
}

export function setupHttpRequestEnvsEndpoint(envs: HttpRequestEnv[]) {
  fetchMock.get("path:/api/http-request/env", envs);
}

/** `POST /api/http-request/secret` answers with `secret`, whatever it's sent. */
export function setupCreateHttpRequestSecretEndpoint(
  secret: StoredHttpRequestSecret,
) {
  fetchMock.post("path:/api/http-request/secret", secret, {
    name: "http-request-secret-post",
  });
}

/** `POST /api/http-request/env` answers with `env`, whatever it's sent. */
export function setupCreateHttpRequestEnvEndpoint(env: StoredHttpRequestEnv) {
  fetchMock.post("path:/api/http-request/env", env, {
    name: "http-request-env-post",
  });
}
