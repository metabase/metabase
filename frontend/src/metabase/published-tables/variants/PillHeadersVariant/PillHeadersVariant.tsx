import type { VariantProps } from "../../pages/PublishedTablePage/PublishedTablePage";
import { FocusVariant } from "../FocusVariant/FocusVariant";

/**
 * Refined, with the column headings of the tables list in Data Studio: pills
 * on the card's own background instead of a grey band.
 */
export function PillHeadersVariant(props: VariantProps) {
  return (
    <FocusVariant
      {...props}
      withSegmentPicker
      showAllColumns
      isRefined
      withPillHeaders
    />
  );
}
