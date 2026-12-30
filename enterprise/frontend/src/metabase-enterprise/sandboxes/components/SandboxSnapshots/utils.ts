import _ from "underscore";

import type {
  CardId,
  RereadSandboxSnapshotsResponse,
  SandboxQuestion,
} from "metabase-types/api";

import { getReachedQuestions } from "../../utils";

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

const getReplacedIds = (reread: RereadSandboxSnapshotsResponse): CardId[] =>
  Object.keys(reread.replacements).map((id) => parseInt(id, 10));

/**
 * The snapshots a re-read of `rereadIds` replaces without having been asked to: `rereadBelow`, which the re-read ones
 * read and which are copied from their originals again, and `repointed`, which read a replaced one and keep their
 * query apart from that reference.
 */
export const getAlsoReplacedIds = (
  snapshots: SandboxQuestion[],
  reread: RereadSandboxSnapshotsResponse,
  rereadIds: CardId[],
): { rereadBelow: CardId[]; repointed: CardId[] } => {
  const reachedIds = new Set(
    getReachedQuestions(rereadIds, snapshots).map(({ id }) => id),
  );
  const [rereadBelow, repointed] = _.partition(
    getReplacedIds(reread).filter((id) => !rereadIds.includes(id)),
    (id) => reachedIds.has(id),
  );
  return { rereadBelow, repointed };
};

/**
 * The snapshots of the draft after a re-read of `rereadIds`: those its query reads at any depth, `queryIds` being the
 * ids it reads directly. A repointed snapshot still has the query of the one it replaces, so it keeps its state.
 */
export const getRereadSnapshots = (
  snapshots: SandboxQuestion[],
  reread: RereadSandboxSnapshotsResponse,
  rereadIds: CardId[],
  queryIds: CardId[],
): SandboxQuestion[] => {
  const { repointed } = getAlsoReplacedIds(snapshots, reread, rereadIds);
  const replacedByCopyId = new Map(
    snapshots
      .filter(({ id }) => repointed.includes(id))
      .map((snapshot) => [reread.replacements[snapshot.id], snapshot]),
  );
  const copies = reread.questions.map((copy) => {
    const replaced = replacedByCopyId.get(copy.id);
    return replaced != null
      ? { ...copy, ..._.pick(replaced, "state", "reread_error") }
      : copy;
  });
  return getReachedQuestions(queryIds, [...snapshots, ...copies]);
};
