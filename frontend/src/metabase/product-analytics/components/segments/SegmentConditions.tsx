import { FilterPill } from "metabase/querying/filters/components/FilterPanel/FilterPill";
import { Flex, Stack, Text } from "metabase/ui";
import * as Lib from "metabase-lib";
import type { Segment } from "metabase-types/api";

import { readSegmentDefinition } from "../../segments";

const STAGE_INDEX = -1;

type SegmentConditionsProps = {
  segment: Segment;
  metadataProvider: Lib.MetadataProvider;
};

const getConditionNames = (
  metadataProvider: Lib.MetadataProvider,
  segment: Segment,
): string[] => {
  const query = readSegmentDefinition(metadataProvider, segment.definition);
  return query !== null
    ? Lib.filters(query, STAGE_INDEX).map(
        (filter) => Lib.displayInfo(query, STAGE_INDEX, filter).displayName,
      )
    : [];
};

/** A segment's description and its conditions as read-only pills. */
export const SegmentConditions = ({
  segment,
  metadataProvider,
}: SegmentConditionsProps) => {
  const conditionNames = getConditionNames(metadataProvider, segment);

  return (
    <Stack gap="sm">
      {segment.description && (
        <Text size="sm" c="text-secondary">
          {segment.description}
        </Text>
      )}
      <Flex gap="xs" wrap="wrap">
        {conditionNames.map((name, index) => (
          <FilterPill key={index} readOnly>
            {name}
          </FilterPill>
        ))}
      </Flex>
    </Stack>
  );
};
