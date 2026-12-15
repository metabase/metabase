import type { Plugin } from "vite";

import { DATA_APP_GLOBALS } from "../constants/bundle";

const REQUIRE_CALL = /(?<![\w$.])require\s*\(/;

/**
 * The `require` the data-app IIFE declares. It returns the host global the
 * bundle's imports get for each external module, and throws for any other.
 */
function getDataAppRequireSource() {
  const cases = Object.entries(DATA_APP_GLOBALS).map(
    ([id, globalName]) =>
      `    case ${JSON.stringify(id)}: return globalThis[${JSON.stringify(globalName)}];`,
  );

  return [
    "var require = function (id) {",
    "  switch (id) {",
    ...cases,
    "  }",
    `  throw new Error('Data apps can\\'t require "' + id + '".');`,
    "};",
  ].join("\n");
}

interface RequireCall {
  id: string;
  isOptional: boolean;
}

type AstNode = { type: string } & Record<string, unknown>;

function isAstNode(value: unknown): value is AstNode {
  return (
    typeof value === "object" &&
    value !== null &&
    "type" in value &&
    typeof value.type === "string"
  );
}

const FUNCTION_TYPES = new Set([
  "FunctionDeclaration",
  "FunctionExpression",
  "ArrowFunctionExpression",
]);

function isIdentifierNamed(value: unknown, name: string) {
  return isAstNode(value) && value.type === "Identifier" && value.name === name;
}

function hasRequireParam(node: AstNode) {
  return (
    Array.isArray(node.params) &&
    node.params.some((param) => isIdentifierNamed(param, "require"))
  );
}

function getRequiredId(node: AstNode): string | null {
  if (
    node.type !== "CallExpression" ||
    !isIdentifierNamed(node.callee, "require") ||
    !Array.isArray(node.arguments)
  ) {
    return null;
  }

  const argument: unknown = node.arguments[0];

  return isAstNode(argument) &&
    argument.type === "Literal" &&
    typeof argument.value === "string"
    ? argument.value
    : null;
}

/**
 * The `require("…")` calls in an ESTree AST, other than those of a function
 * with its own `require` parameter, as a bundled UMD or browserify module has.
 */
function findRequireCalls(program: unknown): RequireCall[] {
  const calls: RequireCall[] = [];

  const visit = (value: unknown, isInTryBlock: boolean): void => {
    if (Array.isArray(value)) {
      value.forEach((item) => visit(item, isInTryBlock));
      return;
    }

    if (!isAstNode(value)) {
      return;
    }

    if (FUNCTION_TYPES.has(value.type) && hasRequireParam(value)) {
      return;
    }

    if (value.type === "TryStatement") {
      // CommonJS packages load an optional module with a require in a `try`
      // block, which catches the helper's throw.
      visit(value.block, true);
      visit(value.handler, isInTryBlock);
      visit(value.finalizer, isInTryBlock);
      return;
    }

    const id = getRequiredId(value);

    if (id !== null) {
      calls.push({ id, isOptional: isInTryBlock });
    }

    Object.values(value).forEach((child) => visit(child, isInTryBlock));
  };

  visit(program, false);

  return calls;
}

function getUnavailableRequireMessage(
  requiredIds: string[],
  getImporters: (id: string) => string[],
) {
  const lines = requiredIds.map((id) => {
    const importers = getImporters(id);

    return importers.length > 0
      ? `  - "${id}", required by ${importers.join(", ")}`
      : `  - "${id}"`;
  });

  return [
    "The data app calls require() on modules the data-app frame doesn't provide, so it would fail on load:",
    ...lines,
    `A data app can only require ${Object.keys(DATA_APP_GLOBALS).join(", ")}. Install the module so it's bundled, and don't mark it external.`,
  ].join("\n");
}

/**
 * Lets CommonJS dependencies `require` React, ReactDOM and the SDK in a data app.
 *
 * Rolldown bundles each `require()` of a module it resolves, but leaves one of
 * an external module unchanged in IIFE output, and the data-app frame has no
 * `require`. So the IIFE declares its own, which reads the same host globals as
 * the bundle's imports. Bundles that never call `require` don't get it.
 *
 * The build fails when the bundle requires a module the frame doesn't provide,
 * outside a `try` block, rather than crashing the app on load.
 */
export function dataAppRequirePlugin(): Plugin {
  return {
    name: "metabase-data-app-require",

    intro: (chunk) =>
      Object.values(chunk.modules).some(
        ({ code }) => code !== null && REQUIRE_CALL.test(code),
      )
        ? getDataAppRequireSource()
        : "",

    renderChunk(code) {
      if (!REQUIRE_CALL.test(code)) {
        return null;
      }

      const unavailableIds = [
        ...new Set(
          findRequireCalls(this.parse(code))
            .filter(
              ({ id, isOptional }) =>
                !isOptional && !Object.hasOwn(DATA_APP_GLOBALS, id),
            )
            .map(({ id }) => id),
        ),
      ];

      if (unavailableIds.length > 0) {
        const getImporters = (id: string) =>
          [...this.getModuleIds()].filter((moduleId) =>
            this.getModuleInfo(moduleId)?.importedIds.includes(id),
          );

        this.error(getUnavailableRequireMessage(unavailableIds, getImporters));
      }

      return null;
    },
  };
}
