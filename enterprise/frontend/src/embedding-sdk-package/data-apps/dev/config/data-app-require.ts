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

/**
 * Lets CommonJS dependencies `require` React, ReactDOM and the SDK in a data app.
 *
 * Rolldown bundles each `require()` of a module it resolves, but leaves one of
 * an external module unchanged in IIFE output, and the data-app frame has no
 * `require`. So the IIFE declares its own, which reads the same host globals as
 * the bundle's imports. Bundles that never call `require` don't get it.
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
