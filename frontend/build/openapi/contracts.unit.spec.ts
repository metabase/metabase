import ts from "typescript";

import {
  type ContractResult,
  type ContractStatus,
  baselineProblems,
  checkContracts,
} from "./contracts";
import {
  COMPILER_OPTIONS,
  ENDPOINT_BUILDER,
  cleanupFixtures,
  programFrom,
} from "./test-fixtures";
import { TypeWalkError, type WalkOptions } from "./type-comparison";
import * as valueConversion from "./value-conversion";

const ENDPOINT_ID = "endpoints:example";

afterEach(cleanupFixtures);

function replaceOnce(source: string, target: string, replacement: string) {
  const index = source.indexOf(target);
  if (index === -1 || source.indexOf(target, index + 1) !== -1) {
    throw new Error(
      `Expected exactly one ${JSON.stringify(target)} in the fixture.`,
    );
  }
  return (
    source.slice(0, index) + replacement + source.slice(index + target.length)
  );
}

function check({
  frontend,
  backend,
  endpoint,
  options = {},
  walkOptions,
}: {
  frontend: string;
  backend: string;
  endpoint: string;
  options?: ts.CompilerOptions;
  walkOptions?: WalkOptions;
}) {
  // The builder shares the template's first line, so the line numbers the specs quote stay put.
  const { root, files, program } = programFrom(
    {
      "endpoint.ts": `${ENDPOINT_BUILDER}
    ${frontend}
    const endpoints = { example: ${endpoint} };
  `,
      "types.gen.d.ts": backend,
    },
    { options, checked: ["endpoint.ts"] },
  );
  return checkContracts({
    program,
    endpointFiles: [files["endpoint.ts"] ?? ""],
    generatedFile: files["types.gen.d.ts"] ?? "",
    root,
    walkOptions,
  });
}

function resultFor(results: ContractResult[], part: string) {
  return results.find((result) => result.id === `${ENDPOINT_ID}:${part}`);
}

/** The message lines of a check, without the notes that record the client rules applied. */
function messageFor(results: ContractResult[], part: string) {
  return resultFor(results, part)
    ?.message.split("\n  ")
    .filter((line) => !line.startsWith("note: "));
}

function statuses(results: ContractResult[]): Record<string, ContractStatus> {
  return Object.fromEntries(
    results.map((result) => [result.id, result.status]),
  );
}

const backend = `
  export type Owner = { email: string | null };
  export type Node = { owner: Owner; fields: { id: number }[] };
  export type GetApiErdData = {
    url: "/api/erd/{database-id}";
    path: { "database-id": number };
    query?: { schema?: string };
    body?: never;
  };
  export type GetApiErdResponses = { "2XX": { nodes: Node[] } };
`;
const frontend = `
  type User = { email: string | null };
  type ErdResponse = { nodes: { owner: User; fields: { id: number }[] }[] };
`;
const endpoint = `builder.query<ErdResponse, number>({ query: id => ({ url: \`/api/erd/\${id}\` }) })`;
const responsesDeclaration =
  'export type GetApiErdResponses = { "2XX": { nodes: Node[] } };';

function withResponse(response: string, declarations = "") {
  return replaceOnce(
    backend,
    responsesDeclaration,
    `${declarations} export type GetApiErdResponses = { "2XX": ${response} };`,
  );
}

describe("API contract checks", () => {
  it("should keep checking a typed EndpointBuilder after its variable is renamed", () => {
    const results = check({
      frontend: `${frontend}\ndeclare const renamed: EndpointBuilder;`,
      backend,
      endpoint: replaceOnce(endpoint, "builder.query", "renamed.query"),
    });
    expect(statuses(results)).toEqual({
      [`${ENDPOINT_ID}:request.body`]: "compatible",
      [`${ENDPOINT_ID}:request.path.0`]: "compatible",
      [`${ENDPOINT_ID}:request.query`]: "compatible",
      [`${ENDPOINT_ID}:response.2XX`]: "compatible",
    });
  });

  it.each([
    '["params"]: { schema: 123 },',
    "get params() { return { schema: 123 }; },",
  ])("should not silently ignore request property %s", (property) => {
    const results = check({
      frontend,
      backend,
      endpoint: replaceOnce(endpoint, "url: `", `${property} url: \``),
    });
    expect(statuses(results)).toEqual({
      [`${ENDPOINT_ID}:endpoint`]: "unverified",
    });
  });

  it("should refuse to compare contracts with strict null checking disabled", () => {
    expect(() =>
      check({
        frontend,
        backend,
        endpoint,
        options: { strictNullChecks: false },
      }),
    ).toThrow(/strictNullChecks/);
  });

  it("should fail on malformed generated declarations rather than checking a partial AST", () => {
    expect(() =>
      check({
        frontend,
        backend: `${backend}\nexport type Broken = ;`,
        endpoint,
      }),
    ).toThrow(/Type expected/);
  });

  it("should resolve differently named nested entities without importing generated types into the frontend", () => {
    const results = check({ frontend, backend, endpoint });
    expect(results.map((result) => result.status)).toEqual([
      "compatible",
      "compatible",
      "compatible",
      "compatible",
    ]);
  });

  it("should compare a scalar query argument with its actual path slot, including URL encoding", () => {
    const results = check({
      frontend,
      backend,
      endpoint: replaceOnce(endpoint, "${id}", "${encodeURIComponent(id)}"),
    });
    expect(resultFor(results, "request.path.0")?.status).toBe("compatible");
  });

  it("should reject an incompatible path value despite different parameter names", () => {
    const results = check({
      frontend,
      backend,
      endpoint: replaceOnce(
        endpoint,
        "ErdResponse, number",
        "ErdResponse, string",
      ),
    });
    expect(resultFor(results, "request.path.0")?.status).toBe("mismatch");
  });

  it("should check the query object constructed by the mapper", () => {
    const results = check({
      frontend,
      backend,
      endpoint: replaceOnce(
        endpoint,
        "url: `",
        "params: { unknownKey: 123 }, url: `",
      ),
    });
    expect(resultFor(results, "request.query")?.status).toBe("mismatch");
  });

  it("should not accept a missing required body", () => {
    const results = check({
      frontend,
      backend: replaceOnce(backend, "body?: never", "body: { name: string }"),
      endpoint,
    });
    expect(resultFor(results, "request.body")?.status).toBe("mismatch");
  });

  it("should mark transformed responses unverified instead of comparing the transformed result to the wire response", () => {
    const results = check({
      frontend,
      backend,
      endpoint: replaceOnce(
        endpoint,
        "query: id",
        "transformResponse: () => ({ nodes: [] }), query: id",
      ),
    });
    expect(resultFor(results, "response")?.status).toBe("unverified");
  });

  it.each([
    ["rawResponse: true, url:", "query: id", "response", "unverified"],
    ["rawResponse: false, url:", "query: id", "response.2XX", "compatible"],
    [
      "url:",
      "extraOptions: { rawResponse: true }, query: id",
      "response",
      "unverified",
    ],
    [
      "rawResponse: true, url:",
      "extraOptions: { rawResponse: false }, query: id",
      "response.2XX",
      "compatible",
    ],
  ])(
    "should account for raw responses from %s and %s",
    (url, query, part, status) => {
      const results = check({
        frontend,
        backend,
        endpoint: endpoint.replace("url:", url).replace("query: id", query),
      });
      expect(resultFor(results, part)?.status).toBe(status);
      expect(resultFor(results, "request.path.0")?.status).toBe("compatible");
    },
  );

  it("should record intentional response discards separately from compatibility", () => {
    const results = check({
      frontend,
      backend,
      endpoint: replaceOnce(endpoint, "ErdResponse,", "void,"),
    });
    expect(resultFor(results, "response")?.status).toBe("ignored");
  });

  it("should report dynamic requests as coverage gaps", () => {
    const results = check({
      frontend,
      backend,
      endpoint: "builder.query<ErdResponse, number>({ queryFn: () => ({}) })",
    });
    expect(statuses(results)).toEqual({
      [`${ENDPOINT_ID}:endpoint`]: "unverified",
    });
  });

  it("should match by HTTP method as well as URL", () => {
    const results = check({
      frontend,
      backend,
      endpoint: replaceOnce(endpoint, "url: `", 'method: "POST", url: `'),
    });
    expect(results).toEqual([
      expect.objectContaining({
        id: `${ENDPOINT_ID}:endpoint`,
        status: "unverified",
        message: expect.stringMatching(/No generated operation for POST/),
      }),
    ]);
  });

  it("should fail closed when generation produces no recognizable operations", () => {
    expect(() =>
      check({ frontend, backend: "export type Nothing = {};", endpoint }),
    ).toThrow(/No operations found/);
  });
});

describe("diagnostic messages", () => {
  const route = "GET /api/erd/{database-id}";

  it("should name the backend and frontend types in a response mismatch", () => {
    const results = check({
      frontend: "interface ErdResponse { label: string }",
      backend: withResponse("{ label: number }"),
      endpoint,
    });
    expect(messageFor(results, "response.2XX")).toEqual([
      "$.label (endpoint.ts:10 ErdResponse.label): backend type number is not assignable to frontend type string",
    ]);
  });

  it("should name the frontend and backend types in a request mismatch", () => {
    const results = check({
      frontend,
      backend,
      endpoint: replaceOnce(
        endpoint,
        "ErdResponse, number",
        "ErdResponse, string",
      ),
    });
    expect(messageFor(results, "request.path.0")).toEqual([
      "$: frontend type string is not assignable to backend type number",
    ]);
  });

  it("should name the sides of a property missing from the backend response", () => {
    const results = check({
      frontend: "interface ErdResponse { label: string }",
      backend: withResponse("{ other: string }"),
      endpoint,
    });
    expect(messageFor(results, "response.2XX")).toEqual([
      "$.label (endpoint.ts:10 ErdResponse.label): property required by the frontend type is missing from the backend type",
    ]);
  });

  it("should name the sides of a property missing from the frontend request", () => {
    const results = check({
      frontend,
      backend: replaceOnce(
        backend,
        "query?: { schema?: string }",
        "query: { schema: string }",
      ),
      endpoint: replaceOnce(
        endpoint,
        "url: `",
        'params: { other: "x" }, url: `',
      ),
    });
    expect(messageFor(results, "request.query")).toEqual([
      "$.schema: property required by the backend type is missing from the frontend type",
      "$.other (endpoint.ts:14): frontend sends a field the backend type does not declare",
    ]);
  });

  it("should name the sides of a property that is optional in the backend response", () => {
    const results = check({
      frontend: "interface ErdResponse { label: string | undefined }",
      backend: withResponse("{ label?: string }"),
      endpoint,
    });
    expect(messageFor(results, "response.2XX")).toEqual([
      "$.label (endpoint.ts:10 ErdResponse.label): property is optional in the backend type but required by the frontend type",
    ]);
  });

  it("should name the sides of a property that is optional in the frontend request", () => {
    const results = check({
      frontend: `${frontend} type Query = { schema?: string }; declare const query: Query;`,
      backend: replaceOnce(
        backend,
        "query?: { schema?: string }",
        "query: { schema: string }",
      ),
      endpoint: replaceOnce(endpoint, "url: `", "params: query, url: `"),
    });
    expect(messageFor(results, "request.query")).toEqual([
      expect.stringMatching(
        /^\$\.schema \(endpoint\.ts:\d+ Query\.schema\): property is optional in the frontend type but required by the backend type$/,
      ),
    ]);
  });

  it("should name the route, part and side of an unconstrained backend type", () => {
    const results = check({
      frontend,
      backend: withResponse("unknown"),
      endpoint,
    });
    expect(messageFor(results, "response.2XX")).toEqual([
      `Unconstrained or unresolved types in ${route} response 2XX:`,
      "$: backend type unknown",
    ]);
  });

  it("should locate an unconstrained frontend field", () => {
    const results = check({
      frontend: "interface ErdResponse { nodes: any }",
      backend,
      endpoint,
    });
    expect(messageFor(results, "response.2XX")).toEqual([
      `Unconstrained or unresolved types in ${route} response 2XX:`,
      "ErdResponse.nodes (endpoint.ts:10): frontend type any at $.nodes",
    ]);
  });

  it("should list consumed unconstrained declarations on both sides", () => {
    const results = check({
      frontend:
        "interface ErdResponse { label: any; nodes: { owner: unknown }[] }",
      backend: withResponse(
        "{ label: unknown; nodes: { owner: string }[]; extra: unknown }",
      ),
      endpoint,
    });
    expect(messageFor(results, "response.2XX")).toEqual([
      `Unconstrained or unresolved types in ${route} response 2XX:`,
      "label (types.gen.d.ts:10:48): backend type unknown at $.label",
      "ErdResponse.label (endpoint.ts:10): frontend type any at $.label",
      "owner (endpoint.ts:10:50): frontend type unknown at $.nodes[].owner",
    ]);
  });

  it("should report uncertainty at shared fields without repeatedly expanding the same types", () => {
    const results = check({
      frontend:
        "type F = { value: string }; type ErdResponse = { nested: { first: F }; second: F };",
      backend: withResponse(
        "{ nested: { first: Shared }; second: Shared }",
        "type Shared = { value: unknown };",
      ),
      endpoint,
    });
    const response = resultFor(results, "response.2XX");
    expect(response?.status).toBe("unverified");
    expect(response?.unconstrained).toEqual([
      expect.objectContaining({ paths: ["$.second.value"] }),
    ]);
    expect(response?.message).toContain("same problems as at $.second");
  });

  it("should stop where a recursive pair repeats and keep its consumed gaps", () => {
    const results = check({
      frontend:
        "type ErdResponse = { value: string; children: ErdResponse[]; meta: Record<string, number> };",
      backend: withResponse(
        "Tree",
        "type Tree = { value: unknown; children: Tree[]; meta: Record<string, unknown> };",
      ),
      endpoint,
    });
    expect(
      resultFor(results, "response.2XX")?.unconstrained?.map(
        (position) => position.paths,
      ),
    ).toEqual([["$.value"], ["$.meta[key]"]]);
  });

  it("should name the path parameter of an unconstrained backend path type", () => {
    const results = check({
      frontend,
      backend: replaceOnce(
        backend,
        'path: { "database-id": number }',
        'path: { "database-id": unknown }',
      ),
      endpoint,
    });
    expect(messageFor(results, "request.path.0")).toEqual([
      `Unconstrained or unresolved types in ${route} request path parameter database-id:`,
      "$: backend type unknown",
    ]);
  });

  it("should locate a frontend index signature missing from the backend", () => {
    const results = check({
      frontend:
        "interface ErdResponse { users: Users } interface Users { [key: string]: { id: number } }",
      backend: withResponse("{ users: { alice: { id: number } } }"),
      endpoint,
    });
    expect(messageFor(results, "response.2XX")).toEqual([
      "$.users[key] (endpoint.ts:10 Users[key]): frontend index signature is not declared in the backend schema.",
    ]);
  });

  it("should give only the location of a field declared in a nested type literal", () => {
    const results = check({
      frontend: "type ErdResponse = { meta: { label: string } };",
      backend: withResponse("{ meta: { label: number } }"),
      endpoint,
    });
    expect(messageFor(results, "response.2XX")).toEqual([
      "$.meta.label (endpoint.ts:10): backend type number is not assignable to frontend type string",
    ]);
  });

  it("should keep only the path for a field without a declaration", () => {
    const results = check({
      frontend: 'type ErdResponse = Record<"label", string>;',
      backend: withResponse("{ label: number }"),
      endpoint,
    });
    expect(messageFor(results, "response.2XX")).toEqual([
      "$.label: backend type number is not assignable to frontend type string",
    ]);
  });

  it("should name the frontend union variant that no backend type matches", () => {
    const results = check({
      frontend:
        'type ErdResponse = { kind: "ok" } | { kind: "error"; message?: string };',
      backend: withResponse('{ kind: "ok" }'),
      endpoint,
    });
    expect(messageFor(results, "response.2XX")).toEqual([
      '$: cannot establish frontend field coverage for frontend union variant { kind: "error"; message?: string | undefined; }, which no backend type at this position is assignable to.',
    ]);
  });

  it("should list every mismatch", () => {
    const names = "abcdefg".split("");
    const results = check({
      frontend: `interface ErdResponse { ${names.map((name) => `${name}: string;`).join(" ")} }`,
      backend: withResponse(
        `{ ${names.map((name) => `${name}: number;`).join(" ")} }`,
      ),
      endpoint,
    });
    expect(messageFor(results, "response.2XX")).toEqual(
      names.map(
        (name) =>
          `$.${name} (endpoint.ts:10 ErdResponse.${name}): backend type number is not assignable to frontend type string`,
      ),
    );
  });

  it("should report a deeply nested mismatch at its own path", () => {
    const depth = 12;
    const nest = (leaf: string) =>
      Array.from({ length: depth }).reduce<string>(
        (inner) => `{ child: ${inner} }`,
        `{ label: ${leaf} }`,
      );
    const results = check({
      frontend: `type ErdResponse = ${nest("string")};`,
      backend: withResponse(nest("number")),
      endpoint,
    });
    expect(messageFor(results, "response.2XX")).toEqual([
      `$${".child".repeat(depth)}.label (endpoint.ts:10): backend type number is not assignable to frontend type string`,
    ]);
  });
});

describe("walks that do not finish", () => {
  const growing = "type Grow<T> = { value: T; next: Grow<T[]> };";

  interface SetupOpts {
    frontendTypes: string;
    backendTypes: string;
    options: WalkOptions;
    configureChecker?: (checker: ts.TypeChecker) => void;
  }
  function checkWith({
    frontendTypes,
    backendTypes,
    options,
    configureChecker,
  }: SetupOpts) {
    const { root, files, program } = programFrom({
      "endpoint.ts": `${ENDPOINT_BUILDER}
      ${frontendTypes}
      const endpoints = { example: ${endpoint} };
    `,
      "types.gen.d.ts": backendTypes,
    });
    configureChecker?.(program.getTypeChecker());
    return () =>
      checkContracts({
        program,
        endpointFiles: [files["endpoint.ts"] ?? ""],
        generatedFile: files["types.gen.d.ts"] ?? "",
        root,
        walkOptions: options,
      });
  }

  it("should report the check, type and path when a walk goes past its step budget", () => {
    const run = checkWith({
      frontendTypes:
        "type ErdResponse = { first: { value: unknown }; second: { value: unknown } };",
      backendTypes: withResponse(
        "{ first: { value: string }; second: { value: string } }",
      ),
      options: { walkStepBudget: 3 },
    });
    const results = run();
    expect(resultFor(results, "request.path.0")?.status).toBe("compatible");
    expect(baselineProblems(results, [ENDPOINT_ID])).toEqual([]);
    expect(baselineProblems(results, [])).not.toEqual([]);
    expect(resultFor(results, "response.2XX")?.status).toBe("unverified");
    expect(resultFor(results, "response.2XX")?.message).toContain(
      "API contract check endpoints:example:response.2XX stopped: the field walk went past its budget of 3 steps at $.second in type { value: string; } (ErdResponse.second (endpoint.ts:10))",
    );
  });

  it("should bound the check on a type that grows each time it recurs", () => {
    const run = checkWith({
      frontendTypes: `${growing} type ErdResponse = Grow<string>;`,
      backendTypes: withResponse("Grow<number>", growing),
      options: { walkDepthBudget: 50 },
    });
    expect(resultFor(run(), "response.2XX")?.message).toMatch(
      /^API contract check endpoints:example:response\.2XX stopped: the field walk went past its depth budget of 50 at \$\.next×\d+/,
    );
  });

  it("should report a stack overflow inside a walk with the check, type and path", () => {
    let calls = 0;
    const run = checkWith({
      frontendTypes:
        "type ErdResponse = { nodes: { owner: { email: number } }[] };",
      backendTypes: backend,
      options: {},
      configureChecker: (checker) => {
        const assignable = checker.isTypeAssignableTo.bind(checker);
        jest
          .spyOn(checker, "isTypeAssignableTo")
          .mockImplementation((from, to) => {
            calls += 1;
            if (calls === 2) {
              throw new RangeError("Maximum call stack size exceeded");
            }
            return assignable(from, to);
          });
      },
    });
    expect(resultFor(run(), "response.2XX")?.message).toMatch(
      /^API contract check endpoints:example:response\.2XX stopped: the field walk overflowed the call stack at \$/,
    );
  });

  it("should propagate unexpected checker errors", () => {
    const run = checkWith({
      frontendTypes: frontend,
      backendTypes: backend,
      options: {},
      configureChecker: (checker) => {
        jest.spyOn(checker, "isTypeAssignableTo").mockImplementation(() => {
          throw new Error("unexpected checker error");
        });
      },
    });
    expect(run).toThrow("unexpected checker error");
  });

  it("should report a stack overflow outside a walk with the check", () => {
    const run = checkWith({
      frontendTypes:
        "type ErdResponse = { nodes: { owner: { email: number } }[] };",
      backendTypes: backend,
      options: {},
      configureChecker: (checker) => {
        const symbolType = checker.getTypeOfSymbolAtLocation.bind(checker);
        jest
          .spyOn(checker, "getTypeOfSymbolAtLocation")
          .mockImplementation((symbol, node) => {
            if (symbol.name === "2XX") {
              throw new RangeError("Maximum call stack size exceeded");
            }
            return symbolType(symbol, node);
          });
      },
    });
    expect(resultFor(run(), "response.2XX")?.message).toContain(
      "API contract check endpoints:example:response.2XX stopped: the call stack overflowed outside a type walk",
    );
  });
});

describe("type printing order", () => {
  const orderedBackend = (members: string) =>
    replaceOnce(
      backend,
      "query?: { schema?: string };",
      `query?: { schema?: ${members} };`,
    );
  const orderedEndpoint = (members: string) =>
    `builder.query<ErdResponse, { id: number; schema: ${members} }>({ query: ({ id, schema }) => ({ url: \`/api/erd/\${id}\`, params: { schema } }) })`;

  it("should print unions the same however their members were first written", () => {
    const written = check({
      frontend,
      backend: orderedBackend('"p" | "q" | "r"'),
      endpoint: orderedEndpoint('"s" | "t"'),
    });
    const reversed = check({
      frontend,
      backend: orderedBackend('"r" | "q" | "p"'),
      endpoint: orderedEndpoint('"t" | "s"'),
    });
    expect(resultFor(reversed, "request.query")?.message).toEqual(
      resultFor(written, "request.query")?.message,
    );
    expect(resultFor(written, "request.query")?.message.split("\n  ")).toEqual([
      '$.schema (endpoint.ts:14): frontend value "s" is not assignable to backend type "p" | "q" | "r" | undefined',
      '$.schema (endpoint.ts:14): frontend value "t" is not assignable to backend type "p" | "q" | "r" | undefined',
    ]);
  });

  function checkInBothOrders(
    backendDeclarations: string,
    endpoints: Record<string, { declarations: string; endpoint: string }>,
  ) {
    const { root, files } = programFrom(
      {
        "types.gen.d.ts": backendDeclarations,
        ...Object.fromEntries(
          Object.entries(endpoints).map(
            ([name, { declarations, endpoint }]) => [
              `${name}.ts`,
              `
          export {};
          ${ENDPOINT_BUILDER}
          ${declarations}
          const ${name}Endpoints = { example: ${endpoint} };
        `,
            ],
          ),
        ),
      },
      { checked: [] },
    );
    const generated = files["types.gen.d.ts"] ?? "";
    const endpointFiles = Object.values(files).filter(
      (file) => file !== generated,
    );
    // The program is built twice, so the order the endpoint files are read in is what changes.
    const run = (ordered: string[]) =>
      checkContracts({
        program: ts.createProgram([...ordered, generated], COMPILER_OPTIONS),
        endpointFiles: ordered,
        generatedFile: generated,
        root,
      });
    return {
      inOrder: run(endpointFiles),
      reversed: run([...endpointFiles].reverse()),
    };
  }

  it("should give the same results whichever endpoint file is checked first", () => {
    const { inOrder, reversed } = checkInBothOrders(
      orderedBackend('"p" | "q" | "r"'),
      {
        left: {
          declarations: frontend,
          endpoint: orderedEndpoint('"s" | "t" | "r"'),
        },
        right: {
          declarations: frontend,
          endpoint: orderedEndpoint('"t" | "r" | "s"'),
        },
      },
    );
    expect(reversed).toEqual(inOrder);
  });

  it("should list mapped type properties the same whichever key type was created first", () => {
    const { inOrder, reversed } = checkInBothOrders(
      withResponse("{ a: number; b: number }"),
      {
        keys: {
          declarations: 'type ErdResponse = Record<"b" | "a", number>;',
          endpoint,
        },
        picked: {
          declarations:
            'interface Card { a: string; b: string }\n          type ErdResponse = Pick<Card, "a" | "b">;',
          endpoint,
        },
      },
    );
    expect(reversed).toEqual(inOrder);
    expect(
      inOrder
        .find((result) => result.id === "pickedEndpoints:example:response.2XX")
        ?.message.split("\n  "),
    ).toEqual([
      "$.a (picked.ts:12 Card.a): backend type number is not assignable to frontend type string",
      "$.b (picked.ts:12 Card.b): backend type number is not assignable to frontend type string",
    ]);
  });
});

describe("request comparison rules", () => {
  const frontend = "type ErdResponse = { id: number };";

  it.each([
    ["mismatch", '["a"]', "throws before sending an array body"],
    [
      "unverified",
      '{ name: "n" }',
      "may be supplied by runtime keys or the body",
    ],
  ])(
    "should skip discarded serialization walks after establishing a %s",
    (status, body, reason) => {
      const unexpectedWalk = () => {
        throw new TypeWalkError(
          "This serialization result would be discarded.",
        );
      };
      const queryWalk = jest
        .spyOn(valueConversion, "stringShapes")
        .mockImplementation(unexpectedWalk);
      const bodyWalk = jest
        .spyOn(valueConversion, "jsonField")
        .mockImplementation(unexpectedWalk);
      try {
        const results = check({
          frontend,
          backend: operation({
            method: "Post",
            url: "/api/user/{id}",
            path: "path: { id: number }",
          }),
          endpoint: request(
            "void",
            `() => ({ method: "POST", url: "/api/user/:id", params: { q: 1 }, body: ${body} })`,
          ),
        });
        expect(resultFor(results, "request")).toMatchObject({
          status,
          message: expect.stringContaining(reason),
        });
      } finally {
        queryWalk.mockRestore();
        bodyWalk.mockRestore();
      }
    },
  );

  it.each([
    [
      "undefined params",
      "undefined",
      '{ url: "/api/user", params: arg }',
      "Get",
      "query: { required: string }",
      "request.query",
      "mismatch",
    ],
    [
      "undefined params with a body",
      "undefined",
      '{ method: "POST", url: "/api/user", params: arg, body: { bad: 1 } }',
      "Post",
      "body: { required: string }",
      "request.body",
      "mismatch",
    ],
    [
      "a second question mark belonging to the key",
      "void",
      '{ url: "/api/user??q=yes" }',
      "Get",
      "query: { q: string }",
      "request.query",
      "mismatch",
    ],
    [
      "a structural FormData substitute",
      "Pick<FormData, keyof FormData> & { extra: string }",
      '{ url: "/api/user", body: arg }',
      "Get",
      "query?: never",
      "request.query",
      "unverified",
    ],
    [
      "a conditional spread that skips an empty string",
      "string | null",
      '{ url: "/api/user", params: { q: "kept", ...(arg && { arg }) } }',
      "Get",
      "query: { q: string; arg?: string }",
      "request.query",
      "compatible",
    ],
    [
      "params with no information about own keys",
      "{}",
      '{ url: "/api/user", params: arg }',
      "Get",
      "query: { q?: string }",
      "request.query",
      "unverified",
    ],
    [
      "an opaque nested JSON value",
      "{ nested: {} }",
      '{ url: "/api/user", method: "POST", body: arg }',
      "Post",
      "body: { nested: { key?: string } }",
      "request.body",
      "unverified",
    ],
    [
      "a known empty nested JSON object",
      "void",
      '{ url: "/api/user", method: "POST", body: { nested: {} } }',
      "Post",
      "body: { nested: { key?: string } }",
      "request.body",
      "compatible",
    ],
    [
      "runtime keys spread into params",
      "object",
      '{ url: "/api/user", params: { ...arg, q: "kept" } }',
      "Get",
      "query: { q: string }",
      "request.query",
      "unverified",
    ],
    [
      "a dictionary spread into a nested JSON object",
      "Record<string, string>",
      '{ method: "POST", url: "/api/user", body: { data: { ...arg, q: "kept" } } }',
      "Post",
      "body: { data: { q: string } }",
      "request.body",
      "unverified",
    ],
    [
      "a callable with custom JSON serialization",
      "(() => void) & { toJSON(): string }",
      '{ method: "POST", url: "/api/user", body: { data: arg } }',
      "Post",
      "body: { data?: string }",
      "request.body",
      "unverified",
    ],
    [
      "literal values in a GET body",
      "void",
      '{ url: "/api/user", body: { flag: true, count: 5, enabled: "true" } }',
      "Get",
      'query: { flag: true; count: "5"; enabled: boolean }',
      "request.query",
      "compatible",
    ],
    [
      "a nested JSON discriminator and a fresh Date",
      "void",
      '{ url: "/api/user", method: "POST", body: { items: [{ kind: "new", ok: true }], now: new Date() } }',
      "Post",
      'body: { items: { kind: "new"; ok: true }[]; now: string }',
      "request.body",
      "compatible",
    ],
    [
      "non-finite query values",
      "void",
      '{ url: "/api/user", params: { x: NaN, y: [-Infinity] } }',
      "Get",
      'query: { x: "NaN"; y: "-Infinity"[] }',
      "request.query",
      "compatible",
    ],
    [
      "a non-finite number against a numeric query",
      "void",
      '{ url: "/api/user", params: { x: Number.POSITIVE_INFINITY } }',
      "Get",
      "query: { x: number }",
      "request.query",
      "mismatch",
    ],
    [
      "an empty query array",
      "[]",
      '{ url: "/api/user", params: { x: [], y: arg } }',
      "Get",
      "query?: never",
      "request.query",
      "compatible",
    ],
    [
      "duplicate inline query keys",
      "void",
      '{ url: "/api/user?flag=true&flag=oops" }',
      "Get",
      "query: { flag: boolean }",
      "request.query",
      "unverified",
    ],
    [
      "branded primitive",
      'string & { readonly __brand: "Id" }',
      '{ method: "POST", url: "/api/user", body: { id: arg } }',
      "Post",
      'body: { id: { length: number; __brand: "Id" } }',
      "request.body",
      "mismatch",
    ],
  ])(
    "should handle %s without a false verdict",
    (_name, argument, expression, method, contract, part, status) => {
      const results = check({
        frontend: `${frontend} type Args = ${argument};`,
        backend: `export type ${method}UserData = { url: "/api/user"; ${contract} }; export type ${method}UserResponses = { "2XX": { id: number } };`,
        endpoint: request("Args", `arg => (${expression})`),
      });
      expect(resultFor(results, part)?.status).toBe(status);
    },
  );

  it.each([
    [
      "should handle converted union member without a false verdict",
      '{ kind: "a"; date: Date }',
      '{ kind: "a"; date: string | null } | { kind: "b"; count: number }',
      "compatible",
    ],
    [
      "should handle unsupported conversion against a union without a false verdict",
      "{ value: { toJSON(): { id: string } } }",
      "{ value: { id: string } } | { value: { name: string } }",
      "unverified",
    ],
    [
      "should handle optional symbol without a false verdict",
      "{ inner: { a?: string | symbol; b: number } }",
      "{ inner: { a?: string; b: number | null } }",
      "compatible",
    ],
    [
      "should handle optional function without a false verdict",
      "{ inner: { a?: string | (() => void); b: number } }",
      "{ inner: { a?: string; b: number | null } }",
      "compatible",
    ],
    [
      "should handle JSON index signatures without a false verdict",
      "{ inner: { a: Date; [key: string]: unknown } }",
      "{ inner: { a: string } }",
      "unverified",
    ],
    [
      "should handle own toJSON without a false verdict",
      "{ id: number; toJSON: () => { name: string } }",
      "{ id: number }",
      "unverified",
    ],
    [
      "should handle own getter without a false verdict",
      "{ inner: { get a(): number } }",
      "{ inner: { a: number | null } }",
      "compatible",
    ],
  ])("%s", (_name, argument, backendBody, status) => {
    const results = check({
      frontend: `${frontend} type Args = ${argument};`,
      backend: operation({ method: "Post", body: `body: ${backendBody}` }),
      endpoint: request(
        "Args",
        '(body) => ({ method: "POST", url: "/api/user", body })',
      ),
    });
    expect(resultFor(results, "request.body")?.status).toBe(status);
  });

  function operation({
    method = "Get",
    url = "/api/user",
    path = "path?: never",
    query = "query?: never",
    body = "body?: never",
  } = {}) {
    return `
      export type ${method}UserData = { url: "${url}"; ${body}; ${query}; ${path} };
      export type ${method}UserResponses = { "2XX": { id: number } };
    `;
  }

  function request(argument: string, query: string) {
    return `builder.query<ErdResponse, ${argument}>({ query: ${query} })`;
  }

  it.each(["any", "unknown"])(
    "should leave a %s POST body that may be absent unverified",
    (argument) => {
      const results = check({
        frontend,
        backend: operation({ method: "Post" }),
        endpoint: request(
          argument,
          '(body) => ({ method: "POST", url: "/api/user", body })',
        ),
      });
      expect(resultFor(results, "request.body")).toMatchObject({
        status: "unverified",
        message: expect.stringContaining("own keys are known only at runtime"),
      });
    },
  );

  it.each([
    ['arg ? { ...arg, q: "kept" } : { q: "kept" }', "unverified"],
    ['!arg ? { q: "kept" } : { ...arg, q: "kept" }', "unverified"],
    ['arg ? { q: "kept" } : { q: "other" }', "compatible"],
  ])(
    "should check both branches of conditional params %s",
    (params, status) => {
      const results = check({
        frontend,
        backend: operation({ query: "query: {q: string}" }),
        endpoint: request(
          "Record<string, string> | null",
          `arg => ({ url: "/api/user", params: ${params} })`,
        ),
      });
      expect(resultFor(results, "request.query")?.status).toBe(status);
    },
  );

  it.each([
    ['arg && { ...arg, q: "ok" }', "unverified"],
    ['{ ...arg && { ...arg, q: "ok" }, q: "ok" }', "unverified"],
    ['base ?? { ...arg, q: "ok" }', "unverified"],
    ['base || { ...arg, q: "ok" }', "unverified"],
    ['base ?? { q: "ok" }', "compatible"],
  ])(
    "should track spreads in short-circuit params %s",
    (expression, status) => {
      const results = check({
        frontend,
        backend: operation({ query: "query?: {q?: string}" }),
        endpoint: request(
          "{arg: Record<string, string> | null; base: {q: string} | null}",
          `({arg, base}) => { const params = ${expression}; return { url: "/api/user", params }; }`,
        ),
      });
      expect(resultFor(results, "request.query")?.status).toBe(status);
    },
  );

  it.each([
    ["{ count: arg ? NaN : 2 }", "mismatch"],
    ["arg ? { count: NaN } : { count: 2 }", "mismatch"],
    ["arg ? { count: 2 } : { count: Infinity }", "mismatch"],
    ["arg ? { count: 2 } : { count: 3 }", "compatible"],
  ])(
    "should retain numeric initializers in conditional params %s",
    (params, status) => {
      const results = check({
        frontend,
        backend: operation({ query: "query: {count: number}" }),
        endpoint: request(
          "boolean",
          `arg => ({ url: "/api/user", params: ${params} })`,
        ),
      });
      expect(resultFor(results, "request.query")?.status).toBe(status);
    },
  );

  it.each([
    ["arg ? 1 : NaN", "mismatch"],
    ["arg ?? Number.NEGATIVE_INFINITY", "mismatch"],
    ["arg || Infinity", "mismatch"],
    ["arg ? (arg > 1 ? 2 : NaN) : 0", "mismatch"],
    ['Number["NaN"]', "mismatch"],
    ["NaN!", "mismatch"],
    ["arg ?? 0", "compatible"],
    ["NaN || 42", "compatible"],
    ["Math.abs(arg ?? 2) ?? Infinity", "compatible"],
    ["(arg ? NaN : 2) || 42", "compatible"],
    ["arg ? 1 : -Number['POSITIVE_INFINITY']", "mismatch"],
    ["arg ? 1 : 2", "compatible"],
  ])(
    "should check numeric alternatives in %s across URL channels",
    (expression, status) => {
      const results = check({
        frontend,
        backend: operation({
          url: "/api/user/{id}",
          path: "path: {id: number}",
          query: "query: {count: number; ids: number[]}",
        }),
        endpoint: request(
          "number | null",
          `arg => { const count = ${expression}; return { url: \`/api/user/\${count}\`, params: {count, ids: [count]} }; }`,
        ),
      });
      expect(resultFor(results, "request.path.0")?.status).toBe(status);
      const query = resultFor(results, "request.query");
      expect(query?.status).toBe(status);
      expect(query?.message.includes("$.count")).toBe(status === "mismatch");
      expect(query?.message.includes("$.ids")).toBe(status === "mismatch");
    },
  );

  it.each([
    ["const count = NaN", "mismatch"],
    [
      "const limit = Number.POSITIVE_INFINITY; const count = -limit",
      "mismatch",
    ],
    ["let count = NaN; count = 2", "compatible"],
    ["const NaN = 2; const count = NaN", "compatible"],
  ])("should follow immutable numeric query values in %s", (setup, status) => {
    const results = check({
      frontend,
      backend: operation({ query: "query: {count: number}" }),
      endpoint: request(
        "void",
        `() => { ${setup}; return {url: "/api/user", params: {count}}; }`,
      ),
    });
    expect(resultFor(results, "request.query")?.status).toBe(status);
  });

  it("should leave query keys copied from a GET body typed any unverified", () => {
    const results = check({
      frontend,
      backend: operation(),
      endpoint: request(
        "any",
        '(body) => ({ method: "GET", url: "/api/user", body })',
      ),
    });
    expect(resultFor(results, "request.query")).toMatchObject({
      status: "unverified",
      message: expect.stringContaining("own keys are known only at runtime"),
    });
    expect(resultFor(results, "request.body")?.status).toBe("compatible");
  });

  it.each([
    ["number", "string", "compatible"],
    ["bigint", "string", "compatible"],
    ["number", "number", "compatible"],
    ["number", '"5"', "mismatch"],
    ["number", "boolean", "mismatch"],
    ["5", '"5"', "compatible"],
  ])(
    "should compare %s sent in the URL with backend %s",
    (argument, target, status) => {
      const results = check({
        frontend,
        backend: operation({
          url: "/api/user/{id}",
          path: `path: {id: ${target}}`,
          query: `query: {q: ${target}}`,
        }),
        endpoint: request(
          argument,
          "(id) => ({ url: `/api/user/${id}`, params: { q: id } })",
        ),
      });
      expect(resultFor(results, "request.path.0")?.status).toBe(status);
      expect(resultFor(results, "request.query")?.status).toBe(status);
    },
  );

  it.each([
    ["number[]", "string[]", "compatible"],
    ["[number, bigint]", "[string, string]", "compatible"],
    ["[number, number]", "[number, number]", "compatible"],
    ["[number, number]", "[number]", "mismatch"],
    ["[number, number]", "[number, boolean]", "mismatch"],
  ])(
    "should compare repeated query values %s with %s",
    (source, target, status) => {
      const results = check({
        frontend,
        backend: operation({ query: `query?: { ids?: ${target} }` }),
        endpoint: request(
          `{ids: ${source}}`,
          '(params) => ({ url: "/api/user", params })',
        ),
      });
      expect(resultFor(results, "request.query")?.status).toBe(status);
    },
  );

  it("should convert fields alongside a recursive JSON subtree", () => {
    const tree = "type Tree = { name: string; children: Tree[] };";
    const results = check({
      frontend: frontend + tree,
      backend:
        tree +
        operation({
          method: "Post",
          body: "body: { inner: { tree: Tree; note?: string; date: string | null } }",
        }),
      endpoint: request(
        "{ inner: {tree: Tree; note: string | undefined; date: Date} }",
        '(body) => ({ method: "POST", url: "/api/user", body })',
      ),
    });
    expect(resultFor(results, "request.body")?.status).toBe("compatible");
  });

  it.each([{ walkStepBudget: 2 }, { walkDepthBudget: 1 }])(
    "should bound JSON conversion with %o and preserve other results",
    (walkOptions) => {
      const body = "{ a: { b: { c: { d: string } } } }";
      const results = check({
        frontend,
        backend: operation({ method: "Post", body: "body: object" }),
        endpoint: request(
          body,
          '(body) => ({ method: "POST", url: "/api/user", body })',
        ),
        walkOptions,
      });
      expect(resultFor(results, "request.body")).toMatchObject({
        status: "unverified",
        message: expect.stringContaining("JSON modelling exceeded"),
      });
      expect(resultFor(results, "request.query")?.status).toBe("compatible");
    },
  );

  it.each([
    ["{ value: Date }", "string", "mismatch"],
    ["{ value: Date }", "string | null", "compatible"],
    ["{ value: Uint8Array }", "{}", "unverified"],
  ])("should model JSON for %s against %s", (args, value, status) => {
    const results = check({
      frontend,
      backend: operation({ method: "Post", body: `body: { value: ${value} }` }),
      endpoint: request(
        args,
        '(body) => ({ method: "POST", url: "/api/user", body })',
      ),
    });
    expect(resultFor(results, "request.body")?.status).toBe(status);
  });
  it.each([
    ['({id,...rest}) => ({url:"/api/user",params:{...rest}})', "unverified"],
    [
      '({id,...rest}) => {const alias=rest;return {url:"/api/user",params:{limit:1,...alias}}}',
      "unverified",
    ],
    ['() => ({url:"/api/user",params:{limit:1}})', "compatible"],
  ])("should track undeclared rest keys in %s", (query, status) => {
    const results = check({
      frontend,
      backend: operation({ query: "query?: {limit?:number}" }),
      endpoint: request("{id:number}", query),
    });
    expect(resultFor(results, "request.query")?.status).toBe(status);
  });

  it.each([
    ["Record<string,string>", "mismatch"],
    ["{[k:string]:string|number;[k:`amount${string}`]:number}", "compatible"],
  ])(
    "should check broad source indexes against a restricted target domain for %s",
    (argument, status) => {
      const body =
        "{[k:string]:string|number|null;[k:`amount${string}`]:number|null}";
      const results = check({
        frontend,
        backend: operation({ method: "Post", body: `body: ${body}` }),
        endpoint: request(
          argument,
          'body=>({method:"POST",url:"/api/user",body})',
        ),
      });
      expect(resultFor(results, "request.body")?.status).toBe(status);
    },
  );

  it.each([
    ["[Date,2]", "[string|null,number]", "compatible"],
    ["[Date,number]", "[string|null,number|null]", "compatible"],
    ["[Date,number]", "[string|null,number]", "mismatch"],
    ["[Date,2]", "[number,string|null]", "mismatch"],
    ["[Date,2]", "[string,number]", "mismatch"],
  ])(
    "should preserve JSON tuple positions for %s against %s",
    (input, tuple, status) => {
      const results = check({
        frontend,
        backend: operation({ method: "Post", body: `body: {entry:${tuple}}` }),
        endpoint: request(
          input,
          'entry=>({method:"POST",url:"/api/user",body:{entry}})',
        ),
      });
      expect(resultFor(results, "request.body")?.status).toBe(status);
    },
  );

  it.each([
    "v=>({url:`/api/user/${v}`})",
    'v=>({url:"/api/user/:v",params:{v}})',
  ])("should flag route-changing values of string in %s", (query) => {
    const results = check({
      frontend,
      backend: operation({ url: "/api/user/{id}", path: "path:{id:string}" }),
      endpoint: request("string", query),
    });
    expect(resultFor(results, "request.path.0")?.status).toBe("unverified");
  });

  it.each([
    ["1", "compatible"],
    ["NaN", "mismatch"],
    ["Number.NEGATIVE_INFINITY", "mismatch"],
    ["arg", "mismatch"],
  ])(
    "should check the JSON value of %s against a required number",
    (value, status) => {
      const results = check({
        frontend,
        backend: operation({
          method: "Post",
          body: "body: {values: number[]}",
        }),
        endpoint: request(
          "number",
          `arg => ({url:"/api/user",method:"POST",body:{values:[${value}]}})`,
        ),
      });
      expect(resultFor(results, "request.body")?.status).toBe(status);
    },
  );

  it("should apply numeric and string index declarations to a copied JSON body", () => {
    const results = check({
      frontend,
      backend: operation({
        method: "Post",
        body: "body: { [k:string]: string | number; [k:number]:number }",
      }),
      endpoint: request(
        "{[k:number]:string}",
        '(body) => ({method:"POST",url:"/api/user",body})',
      ),
    });
    expect(resultFor(results, "request.body")?.status).toBe("mismatch");
  });
  it("should prefer a literal route and leave ambiguous templates unverified", () => {
    const exact = operation({ url: "/api/user/me" });
    const byName = operation({
      url: "/api/user/{name}",
      path: "path:{name:string}",
    }).replaceAll("GetUser", "GetNamedUser");
    const byId = byName
      .replaceAll("GetNamedUser", "GetUserById")
      .replaceAll("{name}", "{id}");
    const endpoint = request("void", '()=>"/api/user/me"');
    const literal = check({ frontend, backend: exact + byName, endpoint });
    expect(resultFor(literal, "request.query")?.status).toBe("compatible");
    expect(resultFor(literal, "request.path.0")).toBeUndefined();
    const ambiguous = check({ frontend, backend: byName + byId, endpoint });
    expect(resultFor(ambiguous, "endpoint")?.message).toContain(
      "Ambiguous backend operations",
    );
  });

  it("should validate a literal and a dynamic path parameter in their route positions", () => {
    const results = check({
      frontend,
      backend: operation({
        url: "/api/{id}/{name}",
        path: "path:{id:number;name:string}",
      }),
      endpoint: request('"ok"', "name=>({url:`/api/bad/${name}`})"),
    });
    expect(resultFor(results, "request.path.0")?.status).toBe("mismatch");
    expect(resultFor(results, "request.path.1")?.status).toBe("compatible");
  });

  it.each([
    ["a,b", "unverified"],
    ["a;b", "unverified"],
    [".\\t", "unverified"],
    ["a ", "unverified"],
    ["%2e%2E", "unverified"],
    ["a%2Cb%3Bc", "compatible"],
    ["a%20", "compatible"],
  ])("should check the raw literal path segment %s", (segment, status) => {
    const results = check({
      frontend,
      backend: operation({ url: "/api/user/{id}", path: "path: {id: string}" }),
      endpoint: request("void", `() => "/api/user/${segment}"`),
    });
    expect(resultFor(results, "request.path.0")?.status).toBe(status);
  });

  it("should reject an empty path segment typed as a literal", () => {
    const results = check({
      frontend,
      backend: operation({ url: "/api/user/{id}", path: "path: {id: string}" }),
      endpoint: request('""', "(id) => ({ url: `/api/user/${id}` })"),
    });
    expect(resultFor(results, "request.path.0")?.status).toBe("mismatch");
  });

  it.each([
    "string",
    'string & { readonly brand: "Name" }',
    "`id-${string}`",
    "Uppercase<string>",
    "`id-${Uppercase<string>}`",
  ])(
    "should leave a path parameter of type %s unverified when its text is unrestricted",
    (argumentType) => {
      const results = check({
        frontend,
        backend: operation({
          url: "/api/user/{name}",
          path: "path: {name: string}",
        }),
        endpoint: request(argumentType, "name => `/api/user/${name}`"),
      });
      expect(resultFor(results, "request.path.0")?.status).toBe("unverified");
    },
  );

  it.each([
    ['"a,b"', "name", "unverified"],
    ['"a;b"', "name", "unverified"],
    ['" "', "name", "unverified"],
    ['". "', "name", "unverified"],
    ['"a\\u001f"', "name", "unverified"],
    ['":name"', "name", "unverified"],
    ['"a,b;c "', "encodeURIComponent(name)", "compatible"],
    ['":name"', "encodeURIComponent(name)", "compatible"],
    ["`${number}`", "name", "unverified"],
    ["`.${number}`", "name", "unverified"],
    ["`${number}`", "encodeURIComponent(name)", "compatible"],
    ["`id:${number}`", "name", "unverified"],
    ["`id,${number}`", "name", "unverified"],
    ["`id-${number} `", "name", "unverified"],
    ["`id-${number}`", "name", "compatible"],
    ["`id/${number}`", "name", "unverified"],
    ["`id?${number}`", "name", "unverified"],
    ["`id-${string}`", "encodeURIComponent(name)", "compatible"],
    ["`id/${string}`", "encodeURIComponent(name)", "compatible"],
    ["`id?${number}`", "encodeURIComponent(name)", "compatible"],
    ["`.${string}`", "encodeURIComponent(name)", "unverified"],
    ["Uppercase<string>", "encodeURIComponent(name)", "unverified"],
    ['"." | `id-${number}`', "name", "unverified"],
    ['".." | `id-${number}`', "encodeURIComponent(name)", "unverified"],
    ['".\\t" | `id-${number}`', "name", "unverified"],
    ['".\\t" | `id-${number}`', "encodeURIComponent(name)", "compatible"],
  ])(
    "should check the path segment for %s interpolated as %s",
    (argumentType, expression, status) => {
      const results = check({
        frontend,
        backend: operation({
          url: "/api/user/{name}",
          path: "path: {name: string}",
        }),
        endpoint: request(
          argumentType,
          `name => \`/api/user/\${${expression}}\``,
        ),
      });
      expect(resultFor(results, "request.path.0")?.status).toBe(status);
    },
  );

  it.each([
    ["name", "`id-${number}`", "unverified"],
    ["name", "`id-${number}` | `user-${string}`", "unverified"],
    ["name", "`id-${string}` | `user-${number}`", "compatible"],
    ["encodeURIComponent(name)", "`id-${number}`", "compatible"],
    ["name", "`id-${string}`", "compatible"],
  ])(
    "should check numeric template text in %s against %s after URL parsing",
    (expression, schema, status) => {
      const results = check({
        frontend,
        backend: operation({
          url: "/api/user/{name}",
          path: `path: {name: ${schema}}`,
        }),
        endpoint: request(
          "`id-${number}`",
          `name => \`/api/user/\${${expression}}\``,
        ),
      });
      expect(resultFor(results, "request.path.0")?.status).toBe(status);
    },
  );

  it.each([
    ["const encode = encodeURIComponent", "encode(name)", "compatible"],
    ["const encoded = encodeURIComponent(name)", "encoded", "compatible"],
    ["", "globalThis.encodeURIComponent(name)", "compatible"],
    ["", "(encodeURIComponent)(name)", "compatible"],
    ["const encode = (x: string) => x", "encode(name)", "mismatch"],
    [
      "let encode = encodeURIComponent; encode = (x) => String(x)",
      "encode(name)",
      "mismatch",
    ],
  ])(
    "should recognize only the global URL encoder in %s / %s",
    (setup, expression, status) => {
      const results = check({
        frontend,
        backend: operation({
          url: "/api/user/{name}",
          path: "path: {name: `id-${number}`}",
        }),
        endpoint: request(
          "`id-${number}`",
          `name => { ${setup}; return \`/api/user/\${${expression}}\`; }`,
        ),
      });
      expect(resultFor(results, "request.path.0")?.status).toBe(status);
    },
  );

  it("should verify template text encoded by a URL tag with a fixed prefix", () => {
    const results = check({
      frontend,
      backend: operation({
        url: "/api/user/{name}",
        path: "path: {name: string}",
      }),
      endpoint: request(
        "`id/${string}`",
        'name => ({ url: "/api/user/:name", params: { name } })',
      ),
    });
    expect(resultFor(results, "request.path.0")?.status).toBe("compatible");
  });

  it.each(["url: '/api/other'", "method: 'POST'"])(
    "should leave the response unverified when extraOptions changes the operation with %s",
    (option) => {
      const results = check({
        frontend,
        backend: operation(),
        endpoint: `builder.query<ErdResponse, void>({query: () => "/api/user", extraOptions: { ${option} }})`,
      });
      expect(resultFor(results, "response")?.status).toBe("unverified");
    },
  );

  it.each([
    '() => ({url: "/api/user/:id", params: { id: NaN }})',
    "() => `/api/user/${-Infinity}`",
    "() => `/api/user/${encodeURIComponent(Number.POSITIVE_INFINITY)}`",
  ])("should reject non-finite numeric path input in %s", (query) => {
    const results = check({
      frontend,
      backend: operation({
        url: "/api/user/{id}",
        path: "path: { id: number }",
      }),
      endpoint: request("void", query),
    });
    expect(resultFor(results, "request.path.0")?.status).toBe("mismatch");
  });

  it("should model a module-local FormData namesake as a plain object", () => {
    const results = check({
      frontend: frontend + " export {}; interface FormData { foo: string }",
      backend: operation(),
      endpoint: request("FormData", '(body) => ({ url: "/api/user", body })'),
    });
    expect(resultFor(results, "request.query")?.status).toBe("mismatch");
  });
  it("should leave a custom media type unverified", () => {
    const results = check({
      frontend,
      backend: operation({ method: "Post", body: "body: { name: string }" }),
      endpoint: request(
        "{name: string}",
        '(body) => ({ method: "POST", url: "/api/user", body, headers: {"Content-Type":"text/plain"} })',
      ),
    });
    expect(resultFor(results, "request.body")?.status).toBe("unverified");
  });
  it("should leave an extraOptions getter unverified", () => {
    const results = check({
      frontend,
      backend: operation(),
      endpoint:
        'builder.query<ErdResponse, void>({ query: () => ({url:"/api/user"}), get extraOptions() { return { rawResponse: true }; } })',
    });
    expect(results.some((result) => result.status === "unverified")).toBe(true);
  });

  it("should inspect nested cache keys after removing the top-level key", () => {
    const results = check({
      frontend: `${frontend} type Args = { __rtkCacheKey?: unknown; child?: Args };`,
      backend: `type Backend = { __rtkCacheKey?: string; child?: Backend }; ${operation({ method: "Post", body: "body: { child?: Backend }" })}`,
      endpoint: request(
        "Args",
        '(body) => ({ method: "POST", url: "/api/user", body })',
      ),
    });
    expect(resultFor(results, "request.body")?.status).toBe("unverified");
  });

  it("should leave conversions in a recursive JSON body unverified", () => {
    const results = check({
      frontend: `${frontend} interface TreeNode { date: Date; children: TreeNode[] }`,
      backend: `type BackendNode = { date: string | null; children: BackendNode[] }; ${operation({ method: "Post", body: "body: BackendNode" })}`,
      endpoint: request(
        "TreeNode",
        '(body) => ({ method: "POST", url: "/api/user", body })',
      ),
    });
    expect(resultFor(results, "request.body")).toMatchObject({
      status: "unverified",
      message: expect.stringContaining(
        "JSON conversions inside a recursive type",
      ),
    });
  });

  it("should finish JSON modelling when a small type graph has millions of paths", () => {
    const graph = Array.from({ length: 25 }, (_, depth) =>
      depth === 0
        ? "type T0 = { value: string | undefined };"
        : `type T${depth} = { a: T${depth - 1}; b: T${depth - 1} };`,
    );
    const results = check({
      frontend: `${frontend} ${graph.join("\n")}`,
      backend: `${graph.join("\n")} ${operation({ method: "Post", body: "body: T24" })}`,
      endpoint: request(
        "T24",
        '(body) => ({ method: "POST", url: "/api/user", body })',
      ),
    });
    expect(resultFor(results, "request.body")?.status).toBe("mismatch");
  });

  it("should compare the text String gives for query values", () => {
    const results = check({
      frontend,
      backend: operation({
        query: "query: { ids: number[]; archived: boolean; limit: number }",
      }),
      endpoint: request(
        "{ ids: (number | null)[]; archived: boolean; limit: number }",
        '(params) => ({ url: "/api/user", params })',
      ),
    });
    const result = resultFor(results, "request.query");
    expect(result?.status).toBe("mismatch");
    expect(result?.message.split("\n  ")).toEqual(
      expect.arrayContaining([
        "$.ids (endpoint.ts:11): property is optional in the frontend type but required by the backend type",
        '$.ids[] (endpoint.ts:11): frontend value "null" is not assignable to backend type number',
      ]),
    );
  });

  it("should compare a recursive JSON body from the declared type at the point it recurs", () => {
    const recursive = (backend: string) =>
      check({
        frontend: `${frontend} interface TreeNode { id: 1; children: TreeNode[] }`,
        backend: `export type BackendNode = ${backend}; ${operation({ method: "Post", body: "body: BackendNode" })}`,
        endpoint: request(
          "TreeNode",
          '(body) => ({ method: "POST", url: "/api/user", body })',
        ),
      });
    expect(
      resultFor(recursive("{ id: 1; children: BackendNode[] }"), "request.body")
        ?.status,
    ).toBe("compatible");
    expect(
      resultFor(
        recursive("{ id: string; children: BackendNode[] }"),
        "request.body",
      )?.status,
    ).toBe("mismatch");
  });

  it("should reject a query key the backend type does not declare", () => {
    const results = check({
      frontend,
      backend: operation({ query: "query?: { other?: boolean }" }),
      endpoint: request(
        "{ ignore_view: boolean }",
        '(params) => ({ url: "/api/user", params })',
      ),
    });
    expect(resultFor(results, "request.query")).toMatchObject({
      status: "mismatch",
      message: expect.stringContaining(
        "$.ignore_view (endpoint.ts:11): frontend sends a field the backend type does not declare",
      ),
    });
  });

  it("should reject a body key the backend type does not declare, at any depth", () => {
    const results = check({
      frontend,
      backend: operation({
        method: "Post",
        body: "body: { user: { name: string } }",
      }),
      endpoint: request(
        "{ user: { name: string; nickname: string } }",
        '(body) => ({ method: "POST", url: "/api/user", body })',
      ),
    });
    expect(resultFor(results, "request.body")).toMatchObject({
      status: "mismatch",
      message: expect.stringContaining(
        "$.user.nickname (endpoint.ts:11): frontend sends a field the backend type does not declare",
      ),
    });
  });

  it("should compare the text String gives for a URL tag with the backend path parameter", () => {
    const results = check({
      frontend,
      backend: operation({
        url: "/api/user/{id}",
        path: "path: { id: number }",
      }),
      endpoint: request(
        "{ id: boolean }",
        '(params) => ({ url: "/api/user/:id", params })',
      ),
    });
    expect(messageFor(results, "request.path.0")).toEqual([
      '$: frontend value "false" is not assignable to backend type number',
      '$: frontend value "true" is not assignable to backend type number',
    ]);
    // The notes name the client rules that produced the texts.
    expect(resultFor(results, "request.path.0")?.message).toMatch(
      /\n {2}note: .*substituteUrlTags/,
    );
  });

  it("should compare the text String gives for a template span with the backend path parameter", () => {
    const results = check({
      frontend,
      backend: operation({
        url: "/api/user/{id}",
        path: "path: { id: number }",
      }),
      endpoint: request("boolean", "(flag) => ({ url: `/api/user/${flag}` })"),
    });
    expect(messageFor(results, "request.path.0")).toEqual([
      '$: frontend value "false" is not assignable to backend type number',
      '$: frontend value "true" is not assignable to backend type number',
    ]);
  });

  it("should send no query parameters for a void params argument", () => {
    const results = check({
      frontend,
      backend: operation(),
      endpoint: request("void", '(params) => ({ url: "/api/user", params })'),
    });
    expect(resultFor(results, "request.query")?.status).toBe("compatible");
  });

  it("should still check the object part of a params argument that may be void", () => {
    const results = check({
      frontend,
      backend: operation(),
      endpoint: request(
        "{ limit: number } | void",
        '(params) => ({ url: "/api/user", params })',
      ),
    });
    expect(resultFor(results, "request.query")?.status).toBe("mismatch");
    expect(messageFor(results, "request.query")).toEqual([
      "$: frontend type { limit: number; } is not assignable to backend type undefined",
    ]);
  });

  it("should require the backend to accept no query when params may be void", () => {
    const results = check({
      frontend,
      backend: operation({ query: "query: { limit: number }" }),
      endpoint: request(
        "{ limit: number } | void",
        '(params) => ({ url: "/api/user", params })',
      ),
    });
    expect(resultFor(results, "request.query")?.status).toBe("mismatch");
  });

  it("should reject a body built from an empty object rest when the backend declares no body", () => {
    const results = check({
      frontend,
      backend: operation({ method: "Delete" }),
      endpoint: request(
        "{ id: number }",
        '({ id, ...body }) => ({ method: "DELETE", url: "/api/user", body })',
      ),
    });
    expect(resultFor(results, "request.body")).toMatchObject({
      status: "mismatch",
      message: expect.stringContaining(
        "$: the client always sends this part, and the backend declares none",
      ),
    });
  });

  it("should leave a body built from an empty object rest unverified against a declared body", () => {
    const results = check({
      frontend,
      backend: operation({
        method: "Delete",
        body: "body?: { reason?: string }",
      }),
      endpoint: request(
        "{ id: number }",
        '({ id, ...body }) => ({ method: "DELETE", url: "/api/user", body })',
      ),
    });
    expect(resultFor(results, "request.body")?.status).toBe("unverified");
  });

  it("should still check an empty object type that is not an object rest", () => {
    const results = check({
      frontend: `${frontend} declare const empty: {};`,
      backend: operation(),
      endpoint: request("void", '() => ({ url: "/api/user", params: empty })'),
    });
    expect(resultFor(results, "request.query")?.status).toBe("mismatch");
  });

  it("should reject a URL tag that can become an empty path segment", () => {
    const results = check({
      frontend,
      backend: operation({
        url: "/api/user/{user-id}",
        path: 'path: { "user-id": number }',
      }),
      endpoint: request(
        "{ id?: number }",
        '(params) => ({ url: "/api/user/:id", params })',
      ),
    });
    expect(resultFor(results, "request.path.0")?.status).toBe("mismatch");
    expect(resultFor(results, "request.path.0")?.message).toMatch(
      /:id may be replaced with an empty string/,
    );
  });

  it("should send a null POST body as an empty JSON object", () => {
    const optional = check({
      frontend,
      backend: operation({ method: "Post", body: "body?: { a?: string }" }),
      endpoint: request(
        "void",
        '() => ({ method: "POST", url: "/api/user", body: null })',
      ),
    });
    expect(resultFor(optional, "request.body")?.status).toBe("compatible");
    const required = check({
      frontend,
      backend: operation({ method: "Post", body: "body: { a: string }" }),
      endpoint: request(
        "void",
        '() => ({ method: "POST", url: "/api/user", body: null })',
      ),
    });
    expect(resultFor(required, "request.body")?.message).toMatch(
      /^\$\.a: property required by the backend type is missing from the frontend type/,
    );
  });
});

describe("incremental enforcement", () => {
  const result: ContractResult = {
    id: "exampleApi:example:response.2XX",
    endpointId: "exampleApi:example",
    kind: "response",
    part: "2XX",
    file: "api.ts",
    line: 10,
    status: "mismatch",
    message: "email is nullable",
  };

  it("should reject new mismatches and permit explicitly baselined debt", () => {
    expect(baselineProblems([result], [])).toHaveLength(1);
    expect(baselineProblems([result], [result.endpointId])).toEqual([]);
  });

  it("should exempt every check on an endpoint whatever its failures", () => {
    expect(
      baselineProblems(
        [
          {
            ...result,
            status: "unverified",
            message: "response schema missing",
          },
          {
            ...result,
            id: "exampleApi:example:request.body",
            kind: "request",
            part: "body",
          },
          {
            ...result,
            id: "exampleApi:example:request.path.0",
            kind: "request",
            part: "path.0",
          },
        ],
        [result.endpointId],
      ),
    ).toEqual([]);
  });

  it.each(["compatible", "ignored"] as const)(
    "should not fail for a %s endpoint that is still exempted",
    (status) => {
      expect(
        baselineProblems([{ ...result, status }], [result.endpointId]),
      ).toEqual([]);
    },
  );

  it("should not fail for an exemption whose endpoint was removed", () => {
    expect(baselineProblems([], [result.endpointId])).toEqual([]);
  });

  it.each(["mismatch", "unverified"] as const)(
    "should enforce a %s once the endpoint exemption is removed",
    (status) => {
      expect(baselineProblems([{ ...result, status }], [])).toHaveLength(1);
    },
  );

  it("should not exempt another API's endpoint with the same name", () => {
    expect(baselineProblems([result], ["anotherApi:example"])).toHaveLength(1);
  });
});

describe("endpoint identities", () => {
  const definition = `
    type EndpointBuilder = { query<R, A>(definition: unknown): unknown };
    declare const builder: EndpointBuilder;
    const tableApi = { example: builder.query<{}, void>({ query: () => ({ url: "/api/user" }) }) };
  `;
  const checkFiles = (sources: Record<string, string>) => {
    const { root, files, program } = programFrom(
      {
        ...Object.fromEntries(
          Object.entries(sources).map(([name, contents]) => [
            name,
            `${contents}\nexport {};`,
          ]),
        ),
        "types.gen.d.ts": `export type GetApiUserData = { url: "/api/user"; body?: never; query?: never; path?: never };
       export type GetApiUserResponses = { "2XX": {} };`,
      },
      { checked: [] },
    );
    const generated = files["types.gen.d.ts"] ?? "";
    const paths = Object.values(files).filter((file) => file !== generated);
    return checkContracts({
      program,
      endpointFiles: paths,
      generatedFile: generated,
      root,
    });
  };

  it("should preserve exemptions across file moves and line changes", () => {
    const before = checkFiles({ "api.ts": definition });
    const after = checkFiles({ "moved/table.ts": `\n\n${definition}` });
    expect(after.map((result) => result.id)).toEqual(
      before.map((result) => result.id),
    );
    expect(after[0]?.endpointId).toBe("tableApi:example");
    expect(after[0]?.file).not.toBe(before[0]?.file);
    expect(after[0]?.line).not.toBe(before[0]?.line);
  });

  it("should identify unsupported factories by declaration names instead of lines", () => {
    const factory = `
      type EndpointBuilder = { mutation<R, A>(definition: unknown): unknown };
      declare const builder: EndpointBuilder;
      const dashboardApi = (() => {
        const updateProperties = () => builder.mutation<{}, void>({});
        return { updateProperties };
      })();
    `;
    const before = checkFiles({ "dashboard.ts": factory });
    const after = checkFiles({ "moved.ts": `\n\n${factory}` });
    expect(before).toEqual([
      expect.objectContaining({
        id: "dashboardApi:updateProperties:endpoint",
        status: "unverified",
      }),
    ]);
    expect(after[0]?.id).toBe(before[0]?.id);
  });

  it.each(["query", "mutation", "infiniteQuery"])(
    "should enforce a renamed %s method after destructuring",
    (method) => {
      const results = checkFiles({
        "api.ts": `
      type EndpointBuilder = { ${method}<R, A>(definition: unknown): unknown };
      declare const builder: EndpointBuilder;
      const { ${method}: read } = builder;
      const api = { example: read<number, void>({ query: () => "/api/user" }) };
    `,
      });
      expect(baselineProblems(results, [])).toEqual([
        expect.stringContaining("api:example:response.2XX"),
      ]);
    },
  );
  it("should keep the same endpoint name in different APIs separate", () => {
    const results = checkFiles({
      "table.ts": definition,
      "other.ts": replaceOnce(definition, "tableApi", "otherApi"),
    });
    expect(new Set(results.map((result) => result.endpointId))).toEqual(
      new Set(["tableApi:example", "otherApi:example"]),
    );
  });

  it("should reject duplicate identities across source files", () => {
    expect(() =>
      checkFiles({ "first.ts": definition, "second.ts": definition }),
    ).toThrow(/Duplicate endpoint identity tableApi:example/);
  });

  it("should require a name instead of falling back to a line number", () => {
    expect(() =>
      checkFiles({
        "unnamed.ts": `
          type EndpointBuilder = { query<R, A>(definition: unknown): unknown };
          declare const builder: EndpointBuilder;
          builder.query<{}, void>({});
        `,
      }),
    ).toThrow(/give its API or factory a named declaration/);
  });
});

describe("batch queryFn requests", () => {
  const backend = `
    export type PostUserData = { url: "/api/user"; body: { id: number | null }; query?: never; path?: never };
    export type PostUserResponses = { "2XX": { id: number } };
  `;
  const frontend = "type Item = { id: number }; type Reply = { id: number };";
  const batchEndpoint = `builder.query<Reply[], Item[]>({
    queryFn: (items, _api, _extraOptions, baseQuery) =>
      Promise.all(
        items.map(async (body) => {
          const response = await baseQuery({ method: "POST", url: "/api/user", body });
          if (response.error !== undefined) {
            return Promise.reject({ error: response.error });
          }
          return response.data as Reply;
        }),
      ).then((data) => ({ data }), (failure: { error: unknown }) => failure),
  })`;

  it("should compare the request of each item and the response it resolves to", () => {
    const results = check({ frontend, backend, endpoint: batchEndpoint });
    expect(statuses(results)).toEqual({
      [`${ENDPOINT_ID}:request.body`]: "compatible",
      [`${ENDPOINT_ID}:request.query`]: "compatible",
      [`${ENDPOINT_ID}:response.2XX`]: "compatible",
    });
  });

  it("should report a mismatched item body and item response", () => {
    const results = check({
      frontend: "type Item = { id: string }; type Reply = { id: string };",
      backend,
      endpoint: batchEndpoint,
    });
    expect(statuses(results)).toEqual({
      [`${ENDPOINT_ID}:request.body`]: "mismatch",
      [`${ENDPOINT_ID}:request.query`]: "compatible",
      [`${ENDPOINT_ID}:response.2XX`]: "mismatch",
    });
  });

  it.each([
    [
      "a second request",
      "if (response.error !== undefined) {",
      'await baseQuery({ method: "POST", url: "/api/user", body }); if (response.error !== undefined) {',
    ],
    [
      "a request that some items skip",
      "const response = await",
      "if (body.id < 0) { return Promise.reject({ error: null }); } const response = await",
    ],
    [
      "a body other than the item",
      'url: "/api/user", body }',
      'url: "/api/user", body: { id: 1 } }',
    ],
    [
      "a mapped list other than the argument",
      "items.map(",
      "items.slice(1).map(",
    ],
    [
      "a changed response",
      "return response.data as Reply;",
      "return { ...(response.data as Reply) };",
    ],
  ])("should leave %s unverified", (_name, target, replacement) => {
    const results = check({
      frontend,
      backend,
      endpoint: replaceOnce(batchEndpoint, target, replacement),
    });
    expect(statuses(results)).toEqual({
      [`${ENDPOINT_ID}:endpoint`]: "unverified",
    });
  });

  it("should not take an array result for a list of item responses", () => {
    const results = check({
      frontend,
      backend,
      endpoint: `builder.query<Reply[], Item>({
        queryFn: async (item, _api, _extraOptions, baseQuery) => {
          const response = await baseQuery({ method: "POST", url: "/api/user", body: item });
          return { data: [response.data as Reply] };
        },
      })`,
    });
    expect(statuses(results)).toEqual({
      [`${ENDPOINT_ID}:endpoint`]: "unverified",
    });
  });
});
