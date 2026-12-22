import type { VariantProps } from "../../pages/PublishedTablePage/PublishedTablePage";
import { ChillVariant } from "../ChillVariant/ChillVariant";

/**
 * Chill Mode with the segments as a row of tabs under the search box, and
 * Filter and Summarize up in the header with the other buttons.
 */
export function ChillTabsVariant(props: VariantProps) {
  return <ChillVariant {...props} segmentsAs="tabs" />;
}
