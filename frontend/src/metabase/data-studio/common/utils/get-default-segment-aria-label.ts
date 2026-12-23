import { t } from "ttag";

/** Accessible label for a segment list item, announcing the default segment. */
export function getDefaultSegmentAriaLabel(
  name: string,
  isDefault: boolean,
): string {
  return isDefault ? t`${name}, default segment` : name;
}
