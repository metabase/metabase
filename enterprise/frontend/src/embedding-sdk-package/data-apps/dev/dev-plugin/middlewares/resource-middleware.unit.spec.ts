import fs from "node:fs";
import os from "node:os";
import path from "node:path";

import type { Connect } from "vite";

import { getResourceMiddleware } from "./resource-middleware";

const ENTITY_ID = "teamListQuestion00001";
const RESOURCE_URL = `/__data-app/resource?model=card&entity_id=${ENTITY_ID}`;
const APP_FOLDER = ["collections", "data_apps", "data_app__teams"];
const INSTANCE_QUERY = { database: 2, stages: [{ "source-table": 15 }] };

const QUESTION_YAML = `
entity_id: ${ENTITY_ID}
collection_id: teamsAppCollection001
dataset_query:
  database: Warehouse
  stages:
  - source-table: [Warehouse, public, teams]
`;

type SetupOpts = {
  url?: string;
  headers?: Record<string, string>;
  toInstanceQuery?: () => Promise<Record<string, unknown>>;
};

let repositoryPath: string;

const setup = async ({
  url = RESOURCE_URL,
  headers = {},
  toInstanceQuery = async () => INSTANCE_QUERY,
}: SetupOpts = {}) => {
  const res = { statusCode: 200, setHeader: jest.fn(), end: jest.fn() };
  const next = jest.fn();
  const middleware = getResourceMiddleware({
    collectionsPath: path.join(repositoryPath, "collections"),
    getAppCollection: () => "teamsAppCollection001",
    toInstanceQuery,
  });

  await middleware(
    // The middleware reads only the URL and the headers of the request.
    { url, headers } as Connect.IncomingMessage,
    // The middleware only sets the status and headers and ends the response.
    res as unknown as Parameters<Connect.NextHandleFunction>[1],
    next,
  );

  return { res, next };
};

describe("getResourceMiddleware", () => {
  beforeEach(() => {
    repositoryPath = fs.mkdtempSync(
      path.join(os.tmpdir(), "data-app-repository-"),
    );
    fs.mkdirSync(path.join(repositoryPath, ...APP_FOLDER), { recursive: true });
    fs.writeFileSync(
      path.join(repositoryPath, ...APP_FOLDER, "team_list.yaml"),
      QUESTION_YAML,
    );
  });

  afterEach(() => {
    fs.rmSync(repositoryPath, { recursive: true });
  });

  it("serves the resource of a file in the repository as JSON", async () => {
    const { res, next } = await setup();

    expect(res.statusCode).toBe(200);
    expect(res.setHeader).toHaveBeenCalledWith(
      "Content-Type",
      "application/json",
    );
    expect(res.end).toHaveBeenCalledWith(
      JSON.stringify({ query: INSTANCE_QUERY }),
    );
    expect(next).not.toHaveBeenCalled();
  });

  it("answers with the reason when it can't read the resource", async () => {
    const { res } = await setup({
      toInstanceQuery: () =>
        Promise.reject(new Error("The instance could not read the query.")),
    });

    expect(res.statusCode).toBe(500);
    expect(res.end).toHaveBeenCalledWith(
      "The instance could not read the query.",
    );
  });

  it("leaves other URLs for the next middleware", async () => {
    const { res, next } = await setup({ url: "/src/index.tsx" });

    expect(next).toHaveBeenCalledTimes(1);
    expect(res.end).not.toHaveBeenCalled();
  });

  it.each(["cross-site", "same-site"])(
    "leaves a %s request, from another page, for the next middleware",
    async (fetchSite) => {
      const { res, next } = await setup({
        headers: { "sec-fetch-site": fetchSite },
      });

      expect(next).toHaveBeenCalledTimes(1);
      expect(res.end).not.toHaveBeenCalled();
    },
  );
});
