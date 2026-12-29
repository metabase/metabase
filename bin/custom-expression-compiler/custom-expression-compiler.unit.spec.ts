import { spawnSync } from "child_process";
import { copyFileSync, mkdtempSync, readFileSync, rmSync } from "fs";
import { tmpdir } from "os";
import { join, resolve } from "path";

import { createMockMetadata } from "__support__/metadata";
import * as Lib from "metabase-lib";

import { type CompilerResponse, compileItem, compileItems } from "./compile";
import parityCases from "./parity-cases.json";
import { type CompilerRequest, parseRequest } from "./request";

// `bun run test-custom-expression-compiler` sets this. The other unit test runs have no bundle to test.
const BUNDLE_PATH = process.env.CUSTOM_EXPRESSION_COMPILER_BUNDLE;
const describeBundle = BUNDLE_PATH ? describe : describe.skip;

const PIPE_BUFFER_BYTES = 64 * 1024;

const METADATA_JSON = readFileSync(
  join(__dirname, "parity-metadata.json"),
  "utf-8",
);

function createRequest(): CompilerRequest {
  const { metadata } = parseRequest(
    `{"metadata": ${METADATA_JSON}, "database_id": 1, "items": []}`,
  );
  const items = parityCases.map(({ table, mode, formula, group_by }) => ({
    key: formula,
    table_id: metadata.tables.find(({ name }) => name === table)?.id,
    mode,
    formula,
    group_by,
  }));
  return parseRequest(JSON.stringify({ metadata, database_id: 1, items }));
}

/** Compiles the items with the metadata that the app builds from the same response. */
function compileInApp({
  metadata,
  database_id,
  items,
}: CompilerRequest): CompilerResponse {
  const { databases, tables, fields, cards } = metadata;
  const provider = Lib.metadataProvider(
    database_id,
    createMockMetadata({ databases, tables, fields, questions: cards }),
  );
  return {
    items: items.map((item) => compileItem(provider, databases[0], item)),
  };
}

function withoutUuids(response: object) {
  return Lib.canonicalizeLibUuids(response);
}

function parseObject(json: string): object {
  const value: unknown = JSON.parse(json);
  if (typeof value !== "object" || value == null) {
    throw new Error("Expected a JSON object");
  }
  return value;
}

describe("custom expression compiler", () => {
  it.each(parityCases.map((parityCase, index) => ({ ...parityCase, index })))(
    "accepts or rejects in the app as expected: $formula",
    ({ index, accept, error }) => {
      const request = createRequest();
      const { items } = compileInApp({
        ...request,
        items: [request.items[index]],
      });

      expect(items[0]).toMatchObject(
        accept ? { ok: true } : { ok: false, error },
      );
    },
  );

  it("gives the same results as the app", () => {
    const request = createRequest();

    expect(withoutUuids(compileItems(request))).toEqual(
      withoutUuids(compileInApp(request)),
    );
  });

  it("leaves out hidden tables and sensitive fields, as the app does", () => {
    const { metadata, ...request } = createRequest();
    const restrictedRequest: CompilerRequest = {
      ...request,
      metadata: {
        ...metadata,
        tables: metadata.tables.map((table) => ({
          ...table,
          data_layer: table.name === "customer" ? "hidden" : table.data_layer,
          fields: table.fields?.map((field) => ({
            ...field,
            visibility_type:
              field.name === "status" ? "sensitive" : field.visibility_type,
          })),
        })),
      },
      items: ["[Customer → Email]", "[Status]", "[Channel]"].map((column) => ({
        key: column,
        table_id: 3,
        mode: "filter",
        formula: `${column} = "web"`,
      })),
    };
    const response = compileItems(restrictedRequest);

    expect(response.items.map(({ ok }) => ok)).toEqual([false, false, true]);
    expect(withoutUuids(response)).toEqual(
      withoutUuids(compileInApp(restrictedRequest)),
    );
  });

  it("groups and sorts an aggregation by the column and unit", () => {
    const { items } = compileItems(createRequest());

    expect(items[0]).toMatchObject({
      key: "Average([Total Cents])",
      node_count: 2,
      query: {
        stages: [
          {
            aggregation: [["avg", {}, ["field", {}, 16]]],
            breakout: [["field", { "temporal-unit": "month" }, 17]],
            "order-by": [
              ["asc", {}, ["field", { "temporal-unit": "month" }, 17]],
            ],
          },
        ],
      },
    });
  });

  it("selects the primary key next to a custom column", () => {
    const { metadata, database_id } = createRequest();
    const { items } = compileItems({
      metadata,
      database_id,
      items: [
        {
          key: "1",
          table_id: 3,
          mode: "expression",
          formula: "[Total Cents] / 100",
        },
      ],
    });

    expect(items[0]).toMatchObject({
      node_count: 3,
      query: {
        stages: [
          {
            expressions: [["/", {}, ["field", {}, 16], 100]],
            fields: [
              ["field", {}, 12],
              ["expression", {}, "Formula"],
            ],
          },
        ],
      },
    });
  });

  it("selects the primary key of the rows that a filter keeps", () => {
    const { metadata, database_id } = createRequest();
    const { items } = compileItems({
      metadata,
      database_id,
      items: [
        {
          key: "1",
          table_id: 3,
          mode: "filter",
          formula: "[Total Cents] > 9007199254740993",
        },
      ],
    });

    expect(items[0]).toMatchObject({
      node_count: 3,
      query: {
        stages: [
          {
            filters: [
              [">", {}, ["field", {}, 16], ["value", {}, "9007199254740993"]],
            ],
            fields: [["field", {}, 12]],
          },
        ],
      },
    });
  });
});

describeBundle("custom expression compiler bundle", () => {
  let directory: string;

  beforeAll(() => {
    // away from the checkout, where the bundle can't fall back on node_modules
    directory = mkdtempSync(join(tmpdir(), "custom-expression-compiler-"));
    copyFileSync(resolve(BUNDLE_PATH ?? ""), join(directory, "compiler.cjs"));
  });

  afterAll(() => {
    rmSync(directory, { recursive: true, force: true });
  });

  function runBundle(input: string) {
    return spawnSync("node", ["compiler.cjs"], {
      cwd: directory,
      input,
      encoding: "utf-8",
      maxBuffer: Infinity,
      timeout: 20000,
    });
  }

  it("gives the same results as the app", () => {
    const request = createRequest();
    const { status, stdout } = runBundle(JSON.stringify(request));

    expect(status).toBe(0);
    expect(withoutUuids(parseObject(stdout))).toEqual(
      withoutUuids(compileInApp(request)),
    );
  });

  it("writes all of a response that is larger than a pipe's buffer", () => {
    const { items, ...request } = createRequest();
    const largeRequest: CompilerRequest = {
      ...request,
      items: Array.from({ length: 10 }, () => items).flat(),
    };
    const { status, stdout } = runBundle(JSON.stringify(largeRequest));

    expect(status).toBe(0);
    expect(stdout.length).toBeGreaterThan(PIPE_BUFFER_BYTES);
    expect(withoutUuids(parseObject(stdout))).toEqual(
      withoutUuids(compileInApp(largeRequest)),
    );
  });

  it.each([
    { name: "text that isn't JSON", input: "{", message: /JSON/ },
    {
      name: "a request without items",
      input: "{}",
      message: /Expected an object with metadata, database_id and items/,
    },
    {
      name: "an aggregation without group_by",
      input: `{"metadata": ${METADATA_JSON}, "database_id": 1, "items": [{"key": "a", "table_id": 3, "mode": "aggregation", "formula": "Count()"}]}`,
      message: /Invalid item at index 0/,
    },
    {
      name: "a table that isn't in the metadata",
      input: `{"metadata": ${METADATA_JSON}, "database_id": 1, "items": [{"key": "a", "table_id": 99, "mode": "filter", "formula": "[ID] = 1"}]}`,
      message: /The metadata has no table 99/,
    },
  ])("fails with a message for $name", ({ input, message }) => {
    const { status, stdout, stderr } = runBundle(input);

    expect(status).toBe(1);
    expect(stdout).toBe("");
    expect(stderr).toMatch(message);
  });
});
