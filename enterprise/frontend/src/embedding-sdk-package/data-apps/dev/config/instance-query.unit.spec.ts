import fetchMock from "fetch-mock";

import { toInstanceQuery } from "./instance-query";

const INSTANCE_URL = "http://localhost:3000";
const ENDPOINT = `${INSTANCE_URL}/api/dataset/instance`;
const EXTERNAL_QUERY = { database: "Warehouse", stages: [] };
const INSTANCE_QUERY = { database: 2, stages: [] };

type SetupOpts = {
  instanceUrl?: string | null;
  apiKey?: string;
};

const setup = ({ instanceUrl = INSTANCE_URL, apiKey }: SetupOpts = {}) =>
  toInstanceQuery({ instanceUrl, apiKey, query: EXTERNAL_QUERY });

describe("toInstanceQuery", () => {
  afterEach(() => {
    fetchMock.removeRoutes().clearHistory();
  });

  it("returns the query the instance converts, asked with the API key", async () => {
    fetchMock.post(ENDPOINT, { query: INSTANCE_QUERY });

    await expect(setup({ apiKey: "mb_test_key" })).resolves.toEqual(
      INSTANCE_QUERY,
    );

    const [call] = fetchMock.callHistory.calls(ENDPOINT);
    expect(JSON.parse(String(call.options.body))).toEqual({
      query: EXTERNAL_QUERY,
    });
    expect(call.options.headers).toMatchObject({ "x-api-key": "mb_test_key" });
  });

  it("asks without a key when there is none", async () => {
    fetchMock.post(ENDPOINT, { query: INSTANCE_QUERY });

    await setup();

    const [call] = fetchMock.callHistory.calls(ENDPOINT);
    expect(call.options.headers).not.toHaveProperty("x-api-key");
  });

  it("asks an instance URL that ends with a slash at the same endpoint", async () => {
    fetchMock.post(ENDPOINT, { query: INSTANCE_QUERY });

    await expect(setup({ instanceUrl: `${INSTANCE_URL}/` })).resolves.toEqual(
      INSTANCE_QUERY,
    );
  });

  it("explains a query the instance refuses", async () => {
    fetchMock.post(ENDPOINT, { status: 400, body: "No table named teams." });

    await expect(setup()).rejects.toThrow(
      "The instance could not read the query: No table named teams.",
    );
  });

  it("refuses an answer without a query", async () => {
    fetchMock.post(ENDPOINT, {});

    await expect(setup()).rejects.toThrow("The instance returned no query.");
  });

  it.each([null, "localhost:3000"])(
    "explains that %s is no instance to ask",
    async (instanceUrl) => {
      await expect(setup({ instanceUrl })).rejects.toThrow(
        "Set DATA_APP_MB_URL to the URL of an instance to run the questions and actions of the repository.",
      );
    },
  );
});
