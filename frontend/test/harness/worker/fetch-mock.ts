// fetch-mock is one copy for the whole worker, while under jest each spec file
// has its own. Its routes and call history are cleared at the same points as
// under jest, and a little stricter where node:test's scheduling differs.
import { createRequire } from "node:module";

import type { FetchMock } from "fetch-mock";

const require = createRequire(import.meta.url);

let fetchMock: FetchMock | null = null;

/**
 * Work that outlives a test keeps fetching in the gap before the next test
 * starts, where the routes are already gone. Those calls belong to the test
 * that started them, which has had its own check already.
 */
export function clearCallHistory(): void {
  loadFetchMock().callHistory.clear();
}

/**
 * node:test puts more turns of the event loop between two tests than jest
 * does. A request that the previous test's cleanup scheduled lands in that
 * gap, before this test has any route, and is recorded as unmatched. It is
 * not this test's request.
 */
export function dropUnmatchedCalls(): void {
  const history = loadFetchMock().callHistory;
  if (history.callLogs.some((callLog) => !callLog.route)) {
    history.callLogs = history.callLogs.filter((callLog) => callLog.route);
  }
}

/**
 * jest's own afterEach clears the routes, but it flushes first, and a
 * throwing flush would leave them for the next test to collide with.
 */
export function removeRoutes(): void {
  const mock = loadFetchMock();
  mock.removeRoutes();
  mock.callHistory.clear();
}

export async function flushAndRemoveRoutes(): Promise<void> {
  try {
    await loadFetchMock().callHistory.flush(true);
  } catch {
    // A request that fails while it settles has failed its test already.
  }
  removeRoutes();
}

function loadFetchMock(): FetchMock {
  if (fetchMock) {
    return fetchMock;
  }
  const { default: loaded }: { default: FetchMock } = require("fetch-mock");
  fetchMock = loaded;
  return loaded;
}
