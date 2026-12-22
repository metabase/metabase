import type { VariantProps } from "../../pages/PublishedTablePage/PublishedTablePage";
import { FocusVariant } from "../FocusVariant/FocusVariant";

/**
 * Every column of the table, drawn as a compact data table: short rows, small
 * text, one emphasized column and the rest quiet. A segment picker sits
 * beside the search box.
 */
export function RefinedVariant(props: VariantProps) {
  return <FocusVariant {...props} withSegmentPicker showAllColumns isRefined />;
}
