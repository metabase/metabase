import type * as Lib from "metabase-lib";

/**
 * The parenthesized arguments of a function as a snippet, like `(${text})${}`, with a field for
 * each required argument. Optional ones are left out. The empty field after the closing
 * parenthesis is where Tab goes after the last argument.
 */
export function argumentsSnippet(clause: Lib.MBQLClauseFunctionConfig) {
  const fields = clause.args
    .filter((arg) => arg.name !== "…" && !arg.optional)
    .map((arg) => "${" + (arg.template ?? arg.name) + "}");

  if (fields.length === 0) {
    return "()";
  }
  return `(${fields.join(", ")})\${}`;
}

export function signatureSnippet(clause: Lib.MBQLClauseFunctionConfig) {
  return clause.displayName + argumentsSnippet(clause);
}
