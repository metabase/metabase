import fetchMock from "fetch-mock";

import { pickDatabaseTables } from "./pick-database-tables";

jest.mock("@inquirer/prompts", () => ({ checkbox: jest.fn() }));
jest.mock("ora", () => ({
  __esModule: true,
  default: () => ({
    start: () => ({ fail: () => undefined }),
  }),
}));

it("reports the schema API error after exhausting its retries", async () => {
  const state = { instanceUrl: "http://localhost:3000", databaseId: 7 };
  const url = `${state.instanceUrl}/api/database/7/schemas`;
  fetchMock.get(url, {
    status: 403,
    body: { message: "Schema access denied" },
  });

  jest.useFakeTimers();
  try {
    const output = pickDatabaseTables(state);
    await jest.runAllTimersAsync();
    expect(await output).toEqual([
      {
        type: "error",
        message:
          "Cannot fetch database schema. Reason: Schema access denied (retried 10 times)",
      },
      state,
    ]);
    expect(fetchMock.callHistory.calls(url)).toHaveLength(10);
  } finally {
    jest.useRealTimers();
  }
});
