import { msgid, ngettext } from "ttag";

import * as Lib from "metabase-lib";
import type { MBQLClauseFunctionConfig } from "metabase-lib";

import { getClauseDefinition, takesPercentileType } from "../../clause";
import { visit } from "../../visitor";
import { error } from "../utils";

function getMaxArgCount(
  clause: Pick<MBQLClauseFunctionConfig, "name" | "hasOptions" | "args">,
  minArgCount: number,
): number {
  if (takesPercentileType(clause.name)) {
    // the compiler has already turned a valid percentile type into an option
    return minArgCount;
  }
  return clause.hasOptions ? minArgCount + 1 : clause.args.length;
}

export function checkArgCount({
  expressionParts,
}: {
  expressionParts: Lib.ExpressionParts | Lib.ExpressionArg;
}) {
  visit(expressionParts, (node) => {
    if (!Lib.isExpressionParts(node)) {
      return;
    }

    const { operator, args: operands } = node;
    const clause = getClauseDefinition(operator);
    if (!clause || operator === "case" || operator === "if") {
      return;
    }

    const { displayName, multiple, hasOptions } = clause;
    const args = clause.args.filter((arg) => !arg.optional);

    if (multiple) {
      const argCount = operands.length;
      const minArgCount = args.length;

      if (argCount < minArgCount) {
        error(
          node,
          ngettext(
            msgid`Function ${displayName} expects at least ${minArgCount} argument`,
            `Function ${displayName} expects at least ${minArgCount} arguments`,
            minArgCount,
          ),
        );
      }
    } else {
      const minArgCount = args.length;
      const maxArgCount = getMaxArgCount(clause, minArgCount);
      if (operands.length < minArgCount || operands.length > maxArgCount) {
        const expectedArgsLength =
          operands.length > maxArgCount && !hasOptions
            ? maxArgCount
            : minArgCount;
        error(
          node,
          ngettext(
            msgid`Function ${displayName} expects ${expectedArgsLength} argument`,
            `Function ${displayName} expects ${expectedArgsLength} arguments`,
            expectedArgsLength,
          ),
        );
      }
    }
  });
}
