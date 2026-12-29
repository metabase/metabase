import fetchMock, { type CallLog } from "fetch-mock";

import { isObject } from "metabase-types/guards";

export function setupPasswordCheckEndpoint() {
  fetchMock.post("path:/api/session/password-check", 204);
}

/**
 * The number of requests so far with this method, and with a URL that
 * contains urlPart. It is synchronous, unlike findRequests, so it can be the
 * callback of a waitFor under fake timers, where an async callback resolves
 * the waitFor before its last act() ends.
 */
export function countRequests(
  method: "PUT" | "POST" | "GET" | "DELETE",
  urlPart = "",
): number {
  return fetchMock.callHistory
    .calls()
    .filter(
      (call) => call.request?.method === method && call.url.includes(urlPart),
    ).length;
}

/**
 * The JSON body of a request that fetch-mock answered. A request with no body
 * gives an empty object.
 */
export function parseRequestBody(call: CallLog): unknown {
  return JSON.parse(String(call.options.body ?? "{}"));
}

/**
 * The JSON body of a request that fetch-mock answered, when it is an object.
 * Any other body gives an empty object.
 */
export function parseObjectRequestBody(call: CallLog): Record<string, unknown> {
  const body = parseRequestBody(call);
  return isObject(body) ? body : {};
}

/**
 * The JSON bodies of the requests that the route named `routeName` answered,
 * in the order they arrived.
 */
export function getRouteRequestBodies(routeName: string): unknown[] {
  return fetchMock.callHistory.calls(routeName).map(parseRequestBody);
}

/**
 * The path and the JSON body of each request that the route named
 * `routeName` answered, in the order they arrived.
 */
export function getRouteRequests(
  routeName: string,
): { pathname: string; body: unknown }[] {
  return fetchMock.callHistory.calls(routeName).map((call) => ({
    pathname: new URL(call.url).pathname,
    body: parseRequestBody(call),
  }));
}

type ResponseInfo = {
  url: string;
  body: any;
};

export async function findRequests(
  method: "PUT" | "POST" | "GET" | "DELETE",
): Promise<ResponseInfo[]> {
  // Ensure all async call history is complete
  await fetchMock.callHistory.flush();

  const calls = fetchMock.callHistory.calls();
  const filteredCalls = calls.filter((call) => call.request?.method === method);

  return Promise.all(
    filteredCalls.map(async (call) => {
      let bodyText = "";

      // Try to get body from options first, then from request
      if (call.options?.body) {
        bodyText = call.options.body.toString();
      } else if (call.request?.body && !call.request.bodyUsed) {
        bodyText = await call.request.clone().text();
      }

      return {
        url: call.url || "",
        body: bodyText ? JSON.parse(bodyText) : {},
      };
    }),
  );
}

/**
 * Returns the bodies of the `method` requests whose URL ends with
 * `urlSuffix`, in the order they were sent.
 */
export async function findRequestBodies({
  method,
  urlSuffix,
}: {
  method: Parameters<typeof findRequests>[0];
  urlSuffix: string;
}): Promise<unknown[]> {
  const requests = await findRequests(method);
  return requests
    .filter(({ url }) => url.endsWith(urlSuffix))
    .map(({ body }): unknown => body);
}

/**
 * The requests sent so far, each with whether it has been answered. Unlike
 * `findRequests`, this does not wait for the requests that are pending.
 */
export function getSentRequests(): { url: string; isAnswered: boolean }[] {
  return fetchMock.callHistory.calls().map((call) => ({
    url: call.url || "",
    isAnswered: call.response != null,
  }));
}
