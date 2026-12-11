import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { getFormulaGenerationRequest } from "./formula-generation-request";

function getRequest({ prompt = "add tax", source = "" } = {}) {
  const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: ORDERS_ID } }],
  });
  return getFormulaGenerationRequest({
    query,
    stageIndex: 0,
    columns: Lib.expressionableColumns(query, 0),
    prompt,
    source,
  });
}

describe("getFormulaGenerationRequest", () => {
  it("sends the trimmed prompt and formula with the columns and the table", () => {
    const result = getRequest({ prompt: " add tax ", source: " [Tax] " });

    expect(result).toMatchObject({
      status: "ok",
      request: { prompt: "add tax", source: "[Tax]", table_name: "Orders" },
    });
  });

  it("leaves out an empty formula", () => {
    const result = getRequest({ source: "  " });

    expect(result.status === "ok" && result.request.source).toBeUndefined();
  });

  it.each([
    [
      { prompt: "a".repeat(501) },
      "AI generation isn't available because the description is longer than 500 characters.",
    ],
    [
      { source: "1".repeat(2001) },
      "AI can't change an expression longer than 2000 characters.",
    ],
  ])("rejects a request over the endpoint limits", (options, message) => {
    expect(getRequest(options)).toEqual({ status: "error", message });
  });
});
