import type { ReactNode } from "react";

import { Box, type BoxProps } from "metabase/ui";
import { EMPTY_CELL_PLACEHOLDER } from "metabase/utils/constants";

type EmptyCellProps = BoxProps & {
  children?: ReactNode;
};

/**
 * The content of a list cell that has no value. Renders a dash by default, or a
 * label such as "None" or "Never run", in the lightest text color.
 */
export function EmptyCell({
  children = EMPTY_CELL_PLACEHOLDER,
  ...props
}: EmptyCellProps) {
  return (
    <Box c="text-disabled" {...props}>
      {children}
    </Box>
  );
}
