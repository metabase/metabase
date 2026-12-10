import { isEmpty } from "metabase/utils/validate";
import type * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

import { getClauseDefinition } from "./clause";

export type FunctionSummaryOptions = {
  database: Pick<Database, "engine" | "features"> | undefined;
  reportTimezone?: string;
};

/** The first sentence of a function's description, as plain text. */
export function getFunctionSummary(
  name: Lib.DefinedClauseName,
  { database, reportTimezone }: FunctionSummaryOptions,
) {
  const description = getClauseDefinition(name).description?.(
    database ?? {},
    reportTimezone,
  );
  if (isEmpty(description)) {
    return undefined;
  }
  return getFirstSentence(description).replace(/[`$]/g, "").trim();
}

/** The text up to the first period that ends a sentence, outside parentheses like "(eg. a)". */
function getFirstSentence(text: string) {
  let depth = 0;
  for (let index = 0; index < text.length; index++) {
    const char = text[index];
    const isSentenceEnd =
      char === "." &&
      depth === 0 &&
      /^\s|^$/.test(text.slice(index + 1, index + 2));
    if (isSentenceEnd) {
      return text.slice(0, index + 1);
    }
    if (char === "(") {
      depth++;
    } else if (char === ")") {
      depth = Math.max(0, depth - 1);
    }
  }
  return text;
}
