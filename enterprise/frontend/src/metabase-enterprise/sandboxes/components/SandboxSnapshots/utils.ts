import type {
  CardId,
  CopySandboxQuestionsResponse,
  SandboxQuestion,
} from "metabase-types/api";

export type SnapshotRow = {
  snapshot: SandboxQuestion;
  depth: number;
};

/**
 * `snapshots` as the rows of a tree: each snapshot once, after the first snapshot that reads it, and a snapshot that
 * no other snapshot reads at depth 0.
 */
export const getSnapshotRows = (
  snapshots: SandboxQuestion[],
): SnapshotRow[] => {
  const snapshotById = new Map(
    snapshots.map((snapshot) => [snapshot.id, snapshot]),
  );
  const readIds = new Set(
    snapshots.flatMap((snapshot) => snapshot.question_ids),
  );
  const listedIds = new Set<CardId>();
  const rows: SnapshotRow[] = [];

  const addRows = (snapshot: SandboxQuestion, depth: number) => {
    if (listedIds.has(snapshot.id)) {
      return;
    }
    listedIds.add(snapshot.id);
    rows.push({ snapshot, depth });
    snapshot.question_ids.forEach((id) => {
      const read = snapshotById.get(id);
      if (read != null) {
        addRows(read, depth + 1);
      }
    });
  };

  snapshots
    .filter((snapshot) => !readIds.has(snapshot.id))
    .forEach((snapshot) => addRows(snapshot, 0));
  // Snapshots that read each other in a circle have no first row.
  snapshots.forEach((snapshot) => addRows(snapshot, 0));
  return rows;
};

export const canReread = (snapshot: SandboxQuestion) =>
  snapshot.state === "changed" && snapshot.reread_error == null;

export const hasNoOriginal = (snapshot: SandboxQuestion) =>
  snapshot.source_question_id == null ||
  snapshot.state === "archived" ||
  snapshot.state === "deleted";

const getReplacedIds = (reread: CopySandboxQuestionsResponse): CardId[] =>
  Object.keys(reread.replacements ?? {}).map((id) => parseInt(id, 10));

/** The snapshots a re-read of `rereadIds` replaces without having been asked to. */
export const getAlsoRereadIds = (
  reread: CopySandboxQuestionsResponse,
  rereadIds: CardId[],
): CardId[] => getReplacedIds(reread).filter((id) => !rereadIds.includes(id));

export const getRereadSnapshots = (
  snapshots: SandboxQuestion[],
  reread: CopySandboxQuestionsResponse,
): SandboxQuestion[] => {
  const goneIds = new Set<CardId>([
    ...getReplacedIds(reread),
    ...(reread.dropped ?? []),
  ]);
  return [
    ...snapshots.filter((snapshot) => !goneIds.has(snapshot.id)),
    ...reread.questions,
  ];
};
