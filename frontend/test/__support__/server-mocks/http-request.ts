import fetchMock from "fetch-mock";

import type {
  HttpRequestEnv,
  HttpRequestEnvId,
  HttpRequestSecret,
  HttpRequestSecretId,
  StoredHttpRequestEnv,
  StoredHttpRequestSecret,
} from "metabase-types/api";

export function setupHttpRequestSecretsEndpoint(secrets: HttpRequestSecret[]) {
  fetchMock.get("path:/api/ee/http-request/secret", secrets);
}

export function setupHttpRequestEnvsEndpoint(envs: HttpRequestEnv[]) {
  fetchMock.get("path:/api/ee/http-request/env", envs);
}

/** `POST /api/ee/http-request/secret` answers with `secret`, whatever it's sent. */
export function setupCreateHttpRequestSecretEndpoint(
  secret: StoredHttpRequestSecret,
) {
  fetchMock.post("path:/api/ee/http-request/secret", secret, {
    name: "http-request-secret-post",
  });
}

/** `POST /api/ee/http-request/env` answers with `env`, whatever it's sent. */
export function setupCreateHttpRequestEnvEndpoint(env: StoredHttpRequestEnv) {
  fetchMock.post("path:/api/ee/http-request/env", env, {
    name: "http-request-env-post",
  });
}

/** `PUT /api/ee/http-request/secret/:id` answers with `secret`, whatever it's sent. */
export function setupUpdateHttpRequestSecretEndpoint(
  secret: StoredHttpRequestSecret,
) {
  fetchMock.put(`path:/api/ee/http-request/secret/${secret.id}`, secret, {
    name: `http-request-secret-${secret.id}-put`,
  });
}

export function setupDeleteHttpRequestSecretEndpoint(id: HttpRequestSecretId) {
  fetchMock.delete(`path:/api/ee/http-request/secret/${id}`, 204, {
    name: `http-request-secret-${id}-delete`,
  });
}

/** `PUT /api/ee/http-request/env/:id` answers with `env`, whatever it's sent. */
export function setupUpdateHttpRequestEnvEndpoint(env: StoredHttpRequestEnv) {
  fetchMock.put(`path:/api/ee/http-request/env/${env.id}`, env, {
    name: `http-request-env-${env.id}-put`,
  });
}

export function setupDeleteHttpRequestEnvEndpoint(id: HttpRequestEnvId) {
  fetchMock.delete(`path:/api/ee/http-request/env/${id}`, 204, {
    name: `http-request-env-${id}-delete`,
  });
}
