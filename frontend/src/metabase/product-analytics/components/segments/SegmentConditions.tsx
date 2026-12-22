import { FilterPill } from "metabase/querying/filters/components/FilterPanel/FilterPill";
import { Flex, Stack, Text } from "metabase/ui";
import * as Lib from "metabase-lib";

const STAGE_INDEX = -1;

type SegmentConditionsProps = {
  description?: string | null;
  /** The query whose filters are the conditions. */
  query: Lib.Query;
};

/** Conditions as read-only pills, after what they're described as, if anything. */
export const SegmentConditions = ({
  description,
  query,
}: SegmentConditionsProps) => (
  <Stack gap="sm">
    {description && (
      <Text size="sm" c="text-secondary">
        {description}
      </Text>
    )}
    <Flex gap="xs" wrap="wrap">
      {Lib.filters(query, STAGE_INDEX).map((filter, index) => (
        <FilterPill key={index} readOnly>
          {Lib.displayInfo(query, STAGE_INDEX, filter).displayName}
        </FilterPill>
      ))}
    </Flex>
  </Stack>
);
