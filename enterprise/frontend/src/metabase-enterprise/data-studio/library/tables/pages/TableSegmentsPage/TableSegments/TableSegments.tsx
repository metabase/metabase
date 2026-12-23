import { t } from "ttag";

import { trackSegmentCreateStarted } from "metabase/common/data-studio/analytics";
import { getUserCanWriteSegments } from "metabase/common/data-studio/selectors";
import { DefaultSegmentBadge } from "metabase/data-studio/common/components/DefaultSegmentBadge";
import {
  EntityList,
  EntityListItem,
} from "metabase/data-studio/common/components/EntityList";
import { getDefaultSegmentAriaLabel } from "metabase/data-studio/common/utils";
import { useSelector } from "metabase/redux";
import { Flex } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { Table, TableId } from "metabase-types/api";

type TableSegmentsProps = {
  table: Table;
};

export function TableSegments({ table }: TableSegmentsProps) {
  const canWriteSegments = useSelector((state) =>
    getUserCanWriteSegments(state, table.collection != null),
  );
  const segments = table.segments ?? [];

  return (
    <Flex direction="column" flex={1}>
      <EntityList
        items={segments}
        title={t`Segments`}
        emptyState={{
          icon: "segment",
          title: t`No segments yet`,
          message: t`Create a segment to filter rows in this table.`,
        }}
        newButtonProps={
          canWriteSegments
            ? {
                label: t`New segment`,
                url: Urls.dataStudioPublishedTableSegmentNew(table.id),
                trackClickEvent: () =>
                  trackSegmentCreateStarted(
                    "data_studio_segments",
                    // Unjustified type cast. FIXME
                    table.id as TableId,
                  ),
              }
            : undefined
        }
        renderItem={(segment) => {
          const isDefault = segment.id === table.default_segment_id;

          return (
            <EntityListItem
              key={segment.id}
              name={segment.name}
              description={segment.definition_description}
              icon="segment"
              href={Urls.dataStudioPublishedTableSegment(table.id, segment.id)}
              badge={isDefault ? <DefaultSegmentBadge /> : undefined}
              ariaLabel={getDefaultSegmentAriaLabel(segment.name, isDefault)}
            />
          );
        }}
      />
    </Flex>
  );
}
