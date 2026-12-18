import { ForwardRefLink } from "metabase/common/components/Link";
import { modelIconMap } from "metabase/common/utils/icon";
import { Anchor, FixedSizeIcon, Group } from "metabase/ui";
import type { MeasureTest, SegmentTest } from "metabase-types/api";

import { useTableItemTestUrls } from "../../hooks/use-table-item-test-urls";
import {
  TABLE_ITEMS,
  type TableItemId,
  type TableItemKind,
} from "../../table-items";

type TableItemLinkProps = {
  readonly kind: TableItemKind;
  readonly itemId: TableItemId;
};

function TableItemLink({ kind, itemId }: TableItemLinkProps) {
  const { data: item } = TABLE_ITEMS[kind].useGetItemQuery(itemId);
  const urls = useTableItemTestUrls(kind);

  if (!item || !urls) {
    return null;
  }

  return (
    <Group gap="sm" wrap="nowrap">
      <FixedSizeIcon name={modelIconMap[kind]} c="core-brand" />
      <Anchor component={ForwardRefLink} to={urls.getItemUrl(item.id)}>
        {item.name}
      </Anchor>
    </Group>
  );
}

type SegmentLinkProps = {
  readonly test: SegmentTest;
};

export function SegmentLink({ test }: SegmentLinkProps) {
  return <TableItemLink kind="segment" itemId={test.segment_id} />;
}

type MeasureLinkProps = {
  readonly test: MeasureTest;
};

export function MeasureLink({ test }: MeasureLinkProps) {
  return <TableItemLink kind="measure" itemId={test.measure_id} />;
}
