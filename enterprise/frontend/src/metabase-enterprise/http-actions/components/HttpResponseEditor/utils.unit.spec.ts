import type { ActionTestResult } from "metabase-types/api";
import { createMockActionTestResult } from "metabase-types/api/mocks";

import { formatResponsePath, getPickableResponse } from "./utils";

function getRun(body: string, truncated = false): ActionTestResult {
  return createMockActionTestResult({
    response: { status: 200, headers: {}, body, truncated },
  });
}

describe("getPickableResponse", () => {
  it.each<[string, ActionTestResult | undefined, string]>([
    [
      "no test yet",
      undefined,
      "Send a test on the Test tab to pick a field of its JSON response.",
    ],
    [
      "a test without a response",
      createMockActionTestResult({ response: undefined, result: undefined }),
      "The last test got no response.",
    ],
    [
      "a response cut at 1 MB",
      getRun('{"items": [1, 2', true),
      "The last test response was cut at 1 MB, so it can't be read as JSON.",
    ],
    [
      "a response that isn't JSON",
      getRun("<html>Bad gateway</html>"),
      "The last test response isn't a JSON object or list.",
    ],
  ])("says why there's nothing to pick with %s", (_case, run, message) => {
    expect(getPickableResponse(run)).toEqual({ type: "none", message });
  });

  it("picks from a JSON object", () => {
    expect(getPickableResponse(getRun('{"data": {"id": "r_1"}}'))).toEqual({
      type: "fields",
      container: { data: { id: "r_1" } },
    });
  });
});

describe("formatResponsePath", () => {
  it.each<[(string | number)[], string]>([
    [["data", "id"], "data.id"],
    [["items", 0, "name"], "items[0].name"],
    [[0, "id"], "[0].id"],
    [["_links", "$ref"], "_links.$ref"],
    [["error", "detail.text"], "error['detail.text']"],
    [["error", "0"], "error['0']"],
    [["has space", "x-y"], "['has space']['x-y']"],
    [["it's"], "['it\\'s']"],
    [["back\\slash"], "['back\\\\slash']"],
    [[""], "['']"],
  ])("writes %j as %s", (keys, path) => {
    expect(formatResponsePath(keys)).toBe(path);
  });
});
