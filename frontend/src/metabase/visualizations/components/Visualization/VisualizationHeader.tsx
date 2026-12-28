import type { ComponentProps, ReactNode } from "react";

import { Box } from "metabase/ui";
import ChartCaption from "metabase/visualizations/components/ChartCaption";
import { getScalarSizeTier } from "metabase/visualizations/components/ScalarValue/sizing";

type VisualizationHeaderProps = Omit<
  ComponentProps<typeof ChartCaption>,
  "width"
> & {
  hasCaption: boolean;
  cardLevelFilters?: ReactNode;
  width: number;
  height: number;
};

export const VisualizationHeader = ({
  hasCaption,
  cardLevelFilters,
  width,
  height,
  ...captionProps
}: VisualizationHeaderProps) => {
  const cardLevelFiltersOffset = getScalarSizeTier(width, height).menuOffset;

  return (
    <>
      {cardLevelFilters && (
        <Box pos="relative" h={0} flex="0 0 auto">
          <Box
            pos="absolute"
            top={cardLevelFiltersOffset.top}
            left={cardLevelFiltersOffset.right}
            style={{ zIndex: 1 }}
            data-testid="card-level-filters"
          >
            {cardLevelFilters}
          </Box>
        </Box>
      )}
      {hasCaption && (
        <Box pt="0.625rem" px="sm" pb="xs" flex="0 0 auto">
          <ChartCaption {...captionProps} width={width} />
        </Box>
      )}
    </>
  );
};
