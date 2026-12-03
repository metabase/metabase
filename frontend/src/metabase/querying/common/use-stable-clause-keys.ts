import { useState } from "react";

import { type Clause, isSameClause } from "metabase-lib";

type ClauseEntry = {
  clause: Clause | undefined;
  key: number;
};

type Snapshot = {
  entries: ClauseEntry[];
  nextKey: number;
};

function sameClause(a: Clause | undefined, b: Clause | undefined) {
  return a === b || (a != null && b != null && isSameClause(a, b));
}

export function useStableClauseKeys(clauses: readonly (Clause | undefined)[]) {
  const [snapshot, setSnapshot] = useState<Snapshot>({
    entries: [],
    nextKey: 0,
  });

  if (
    snapshot.entries.length === clauses.length &&
    snapshot.entries.every(({ clause }, index) =>
      sameClause(clause, clauses[index]),
    )
  ) {
    return snapshot.entries.map(({ key }) => key);
  }

  // Lib clauses expose identity comparison without exposing their internal UUIDs.
  const available = new Set(snapshot.entries);
  let nextKey = snapshot.nextKey;
  const entries = clauses.map((clause) => {
    for (const entry of available) {
      if (sameClause(entry.clause, clause)) {
        available.delete(entry);
        return entry;
      }
    }
    return { clause, key: nextKey++ };
  });
  setSnapshot({ entries, nextKey });
  return entries.map(({ key }) => key);
}
