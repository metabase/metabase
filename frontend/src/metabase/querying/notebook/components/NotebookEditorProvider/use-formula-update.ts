import { useRef } from "react";

import { useIsCurrentQuery } from "metabase/querying/common/hooks/use-is-current-query";
import type { FormulaPosition } from "metabase/querying/components/FormulaEditor";
import * as Lib from "metabase-lib";

import type { NotebookQueryUpdate } from "../../types";

type PendingRename = {
  query: Lib.Query;
  remove?: (query: Lib.Query) => void;
};

export function useFormulaUpdate(
  query: Lib.Query,
  stageIndex: number,
  type: FormulaPosition["type"],
  updateQuery: NotebookQueryUpdate,
) {
  const isCurrentQuery = useIsCurrentQuery(query, stageIndex);
  const pendingRename = useRef<PendingRename | null>(null);

  // Clicking Remove on another pill blurs the name input before the rename finishes.
  const removeAfterRename = (remove: (query: Lib.Query) => void) => {
    if (pendingRename.current?.query === query) {
      pendingRename.current.remove = remove;
    } else {
      remove(query);
    }
  };

  /** Resolves to `false` when a newer update or a query change drops this one. */
  const updateFormula = async (
    nextQuery: Lib.Query,
    index?: number,
  ): Promise<boolean> => {
    if (index === undefined || index < 0) {
      await updateQuery(nextQuery);
      return true;
    }
    const getClauses =
      type === "expression" ? Lib.expressions : Lib.aggregations;
    const clause = getClauses(query, stageIndex)[index];
    const nextClause = getClauses(nextQuery, stageIndex)[index];
    if (clause === undefined || nextClause === undefined) {
      await updateQuery(nextQuery);
      return true;
    }
    const name = Lib.displayInfo(query, stageIndex, clause).displayName;
    const nextName = Lib.displayInfo(
      nextQuery,
      stageIndex,
      nextClause,
    ).displayName;
    if (name === nextName) {
      await updateQuery(nextQuery, { isInPlaceColumnChange: true });
      return true;
    }

    const rename: PendingRename = { query };
    pendingRename.current = rename;
    const renamedQuery =
      await import("metabase/querying/components/FormulaEditor")
        .then(({ renameDependentFormulas }) =>
          renameDependentFormulas(query, nextQuery, stageIndex, {
            type,
            index,
          }),
        )
        .then((result) => result.query)
        .catch((error) => {
          console.error(error);
          return nextQuery;
        });
    if (pendingRename.current !== rename) {
      return false;
    }
    pendingRename.current = null;
    if (!isCurrentQuery()) {
      return false;
    }
    await updateQuery(renamedQuery, { isInPlaceColumnChange: true });
    rename.remove?.(renamedQuery);
    return true;
  };

  return { updateFormula, removeAfterRename };
}
