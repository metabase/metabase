// PROTOTYPE: the look of the card that holds a table on the ui-compose demo pages.
import type { CardProps } from "metabase/ui";

import { useRomansVersion } from "./use-romans-version";

export type TableCardProps = Pick<
  CardProps,
  "withBorder" | "radius" | "shadow" | "flex"
>;

const ORIGINAL_PROPS: TableCardProps = { withBorder: true };
// The outline in the shadow stands in for the border.
const ROMANS_VERSION_PROPS: TableCardProps = {
  withBorder: false,
  radius: "md",
  shadow: "xs_outline",
  // the card reaches down to the bottom padding of the page
  flex: 1,
};

/** Props to spread on the `Card` around a table: a border, or the look of "Roman's version" when it's on. */
export function useTableCardProps(): TableCardProps {
  const [isRomansVersion] = useRomansVersion();
  return isRomansVersion ? ROMANS_VERSION_PROPS : ORIGINAL_PROPS;
}
