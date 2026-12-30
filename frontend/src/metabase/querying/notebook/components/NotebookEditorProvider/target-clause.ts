import * as Lib from "metabase-lib";

import type { NotebookEditorTarget } from "./types";

type TargetClause<T extends Lib.Clause> = {
  clause?: T;
  index?: number;
  initialExpressionClause?: Lib.DefinedClauseName;
  isClauseRemoved: boolean;
};

export function getTargetClause<T extends Lib.Clause>(
  clauses: T[],
  target: NotebookEditorTarget,
): TargetClause<T> {
  if (target.type === "new") {
    return {
      initialExpressionClause: target.initialExpressionClause,
      isClauseRemoved: false,
    };
  }
  const index = clauses.findIndex((clause) =>
    Lib.isSameClause(clause, target.clause),
  );
  if (index < 0) {
    return { isClauseRemoved: true };
  }
  return { clause: clauses[index], index, isClauseRemoved: false };
}
