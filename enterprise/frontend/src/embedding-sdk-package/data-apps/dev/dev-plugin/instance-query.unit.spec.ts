import { type RequestListener, type Server, createServer } from "node:http";

import fetchMock from "fetch-mock";

import { toInstanceQuery } from "./instance-query";

const INSTANCE_URL = "http://localhost:3000";
const INSTANCE_QUERY_PATH = "/api/dataset/instance";
const ENDPOINT = `${INSTANCE_URL}${INSTANCE_QUERY_PATH}`;
const EXTERNAL_QUERY = { database: "Warehouse", stages: [] };
const INSTANCE_QUERY = { database: 2, stages: [] };

type SetupOpts = {
  instanceUrl?: string | null;
  apiKey?: string;
};

const setup = ({ instanceUrl = INSTANCE_URL, apiKey }: SetupOpts = {}) =>
  toInstanceQuery({ instanceUrl, apiKey, query: EXTERNAL_QUERY });

const servers: Server[] = [];

/** The origin of a local server, on a port the OS picks. */
const listen = (handler: RequestListener) =>
  new Promise<string>((resolve, reject) => {
    const server = createServer(handler);
    servers.push(server);
    server.listen(0, "127.0.0.1", () => {
      const address = server.address();

      if (address === null || typeof address === "string") {
        reject(new Error("The server has no port."));
      } else {
        resolve(`http://127.0.0.1:${address.port}`);
      }
    });
  });

describe("toInstanceQuery", () => {
  afterEach(async () => {
    await Promise.all(
      servers
        .splice(0)
        .map((server) => new Promise((resolve) => server.close(resolve))),
    );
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

  it("sends no x-api-key header without a key", async () => {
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

  it.each([401, 403])(
    "names the API key setting when the instance answers %s",
    async (status) => {
      fetchMock.post(ENDPOINT, { status, body: "Unauthenticated" });

      await expect(setup({ apiKey: "mb_test_key" })).rejects.toThrow(
        `The instance refused to read the query (${status}). Set DATA_APP_MB_API_KEY to an API key in the Administrators group.`,
      );
    },
  );

  it("refuses an answer without a query", async () => {
    fetchMock.post(ENDPOINT, {});

    await expect(setup()).rejects.toThrow("The instance returned no query.");
  });

  it.each([302, 307])(
    "does not follow a %s redirect from the instance, so no other origin gets the API key",
    async (status) => {
      const apiKeysReceived: Record<"instance" | "otherOrigin", unknown[]> = {
        instance: [],
        otherOrigin: [],
      };
      const otherOrigin = await listen((request, response) => {
        apiKeysReceived.otherOrigin.push(request.headers["x-api-key"]);
        response.setHeader("content-type", "application/json");
        response.end(JSON.stringify({ query: INSTANCE_QUERY }));
      });
      const instanceUrl = await listen((request, response) => {
        apiKeysReceived.instance.push(request.headers["x-api-key"]);
        response
          .writeHead(status, {
            location: `${otherOrigin}${INSTANCE_QUERY_PATH}`,
          })
          .end();
      });
      fetchMock.spy(`begin:${instanceUrl}`);

      const query = setup({ instanceUrl, apiKey: "mb_test_key" });
      await Promise.allSettled([query]);

      expect(apiKeysReceived).toEqual({
        instance: ["mb_test_key"],
        otherOrigin: [],
      });
      await expect(query).rejects.toThrow(
        `${instanceUrl} answered with a redirect to ${otherOrigin}${INSTANCE_QUERY_PATH}, which the dev server does not follow.`,
      );
    },
  );

  it.each([null, "localhost:3000"])(
    "refuses a missing or non-http instance URL %s",
    async (instanceUrl) => {
      await expect(setup({ instanceUrl })).rejects.toThrow(
        "Set DATA_APP_MB_URL to the URL of an instance to run the questions and actions of the repository.",
      );
    },
  );
});
