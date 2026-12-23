import { diffLines } from "diff";
import { t } from "ttag";

import type { RemoteSyncEditor } from "metabase-types/api";

export function getDefaultCommitMessage(applicationName: string) {
  return t`Exported from ${applicationName}`;
}

export function getEditorName(editor: RemoteSyncEditor): string {
  const fullName = [editor.first_name, editor.last_name]
    .filter((part) => part != null && part.trim() !== "")
    .join(" ");
  return fullName || editor.email;
}

export type LineCounts = {
  added: number;
  removed: number;
};

export function getLineCounts(
  before: string | null,
  after: string | null,
): LineCounts {
  return diffLines(before ?? "", after ?? "").reduce(
    (counts, part) => ({
      added: counts.added + (part.added ? (part.count ?? 0) : 0),
      removed: counts.removed + (part.removed ? (part.count ?? 0) : 0),
    }),
    { added: 0, removed: 0 },
  );
}
