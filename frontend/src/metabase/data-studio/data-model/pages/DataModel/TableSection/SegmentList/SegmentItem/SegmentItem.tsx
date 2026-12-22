import { DefaultSegmentBadge } from "metabase/data-studio/common/components/DefaultSegmentBadge";
import { EntityListItem } from "metabase/data-studio/common/components/EntityList";
import { getDefaultSegmentAriaLabel } from "metabase/data-studio/common/utils";
import type { Segment } from "metabase-types/api";

type SegmentItemProps = {
  segment: Segment;
  href: string;
  isDefault?: boolean;
};

export function SegmentItem({
  segment,
  href,
  isDefault = false,
}: SegmentItemProps) {
  return (
    <EntityListItem
      name={segment.name}
      description={segment.definition_description}
      icon="segment"
      href={href}
      badge={isDefault ? <DefaultSegmentBadge /> : undefined}
      ariaLabel={getDefaultSegmentAriaLabel(segment.name, isDefault)}
    />
  );
}
