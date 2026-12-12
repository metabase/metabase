import { t } from "ttag";

export type RenamedItem = "column" | "clause";

export function getPillDescription({
  canOpen,
  canRename,
  renamedItem,
}: {
  canOpen: boolean;
  canRename: boolean;
  renamedItem: RenamedItem;
}): string | undefined {
  if (canOpen && canRename) {
    return renamedItem === "column"
      ? t`Press Enter or Space to edit the formula, or F2 to rename the column`
      : t`Press Enter or Space to edit the formula, or F2 to rename it`;
  }
  if (canOpen) {
    return t`Press Enter or Space to edit the formula`;
  }
  if (canRename) {
    return renamedItem === "column"
      ? t`Press F2 to rename the column`
      : t`Press F2 to rename it`;
  }
  return undefined;
}
