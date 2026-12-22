import type { VariantProps } from "../../pages/PublishedTablePage/PublishedTablePage";
import { ChillVariant } from "../ChillVariant/ChillVariant";

/**
 * Chill tabs without the tab row: the segment is the last step of the
 * header's breadcrumbs ("Data / Accounts / All records") and opens a menu of
 * the others.
 */
export function ChillCrumbVariant(props: VariantProps) {
  return <ChillVariant {...props} segmentsAs="breadcrumb" />;
}
