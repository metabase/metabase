import { t } from "ttag";

export type PillKind = "column" | "clause";

export function getPillDescription({
  canOpen,
  canRename,
  kind,
}: {
  canOpen: boolean;
  canRename: boolean;
  kind: PillKind;
}): string | undefined {
  if (canOpen && canRename) {
    return kind === "column"
      ? t`Press Enter or Space to edit the formula, or F2 to rename the column`
      : t`Press Enter or Space to edit the formula, or F2 to rename it`;
  }
  if (canOpen) {
    return t`Press Enter or Space to edit the formula`;
  }
  if (canRename) {
    return kind === "column"
      ? t`Press F2 to rename the column`
      : t`Press F2 to rename it`;
  }
  return undefined;
}
