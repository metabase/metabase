import { t } from "ttag";

export function getPillDescription({
  canOpen,
  canRename,
}: {
  canOpen: boolean;
  canRename: boolean;
}): string | undefined {
  if (canOpen && canRename) {
    return t`Press Enter or Space to edit the formula, or F2 to rename the column`;
  }
  if (canOpen) {
    return t`Press Enter or Space to edit the formula`;
  }
  if (canRename) {
    return t`Press F2 to rename the column`;
  }
  return undefined;
}
