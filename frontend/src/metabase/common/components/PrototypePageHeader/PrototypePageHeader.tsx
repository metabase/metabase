// PROTOTYPE: the page header of "Roman's version" of the ui-compose demo pages:
// the title on the left, the search input and buttons on the right, on one line.
import type { ReactNode } from "react";

import { Flex, type FlexProps, Group, Title } from "metabase/ui";

/** The left and right padding of every page outside Admin in "Roman's version". */
export const PROTOTYPE_PAGE_PADDING_X = "3rem";

/** The space above the title row in "Roman's version", below the app bar or the top bar. */
export const PROTOTYPE_PAGE_PADDING_TOP = "3rem";
export const PROTOTYPE_PAGE_PADDING_BOTTOM = "2rem";

/** Every search input in a prototype page header has this width. */
export const PROTOTYPE_SEARCH_WIDTH = "16rem";

// The height of the inputs and buttons, so a header without them is as tall as one with them.
const HEADER_MIN_HEIGHT = "2rem";

interface PrototypePageHeaderProps extends Omit<FlexProps, "title"> {
  title: ReactNode;
  titleId?: string;
  /** The heading level of the title. Its size is the same at every level. */
  titleOrder?: 1 | 2;
  /** The search input and buttons, shown right-aligned. */
  children?: ReactNode;
}

export function PrototypePageHeader({
  title,
  titleId,
  titleOrder = 1,
  children,
  ...flexProps
}: PrototypePageHeaderProps) {
  return (
    <Flex
      justify="space-between"
      align="center"
      gap="lg"
      mih={HEADER_MIN_HEIGHT}
      {...flexProps}
    >
      <Title order={titleOrder} size="h2" id={titleId}>
        {title}
      </Title>
      {children != null && (
        <Group gap="md" wrap="nowrap">
          {children}
        </Group>
      )}
    </Flex>
  );
}
