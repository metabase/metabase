import type { Plugin } from "vite";

import { DATA_APP_GLOBALS } from "../constants/bundle";

const REQUIRE_CALL = /(?<![\w$.])require\s*\(/;

/**
 * The helper throws a `MODULE_NOT_FOUND` error for a module outside
 * `DATA_APP_GLOBALS`, which a dependency's optional `require` can catch. It is a
 * function declaration, so an app module's own top-level `function require`
 * overrides it.
 */
function getDataAppRequireSource() {
  const cases = Object.entries(DATA_APP_GLOBALS).map(
    ([id, globalName]) =>
      `    case ${JSON.stringify(id)}: return globalThis[${JSON.stringify(globalName)}];`,
  );

  return [
    "function require(id) {",
    "  switch (id) {",
    ...cases,
    "  }",
    `  var error = new Error('Data apps can\\'t require "' + id + '". The host provides only React, React DOM and the SDK, so bundle it instead of keeping it external.');`,
    '  error.code = "MODULE_NOT_FOUND";',
    "  throw error;",
    "}",
  ].join("\n");
}

/**
 * Rolldown bundles each `require()` of a module it resolves, but leaves a
 * `require()` of an external module as it is in IIFE output, and the data-app
 * frame has no `require`.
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
  };
}
