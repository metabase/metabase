import { useDisclosure } from "@mantine/hooks";
import type { ReactNode } from "react";
import { t } from "ttag";

import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { Link } from "metabase/common/components/Link";
import { Icon, Menu } from "metabase/ui";
import * as Lib from "metabase-lib";
import type { IconName, Segment } from "metabase-types/api";

import type { SegmentItem } from "../../segments";

import { SegmentConditions } from "./SegmentConditions";
import { FilterMenuItem, SegmentItemRow } from "./SegmentItemRow";

/** Opening a segment's pages in Data Studio, and removing it. */
export type SegmentActions = {
  editUrl: string;
  revisionsUrl: string;
  onRemove: () => Promise<void>;
};

type SegmentRowProps = {
  segment: Segment;
  metadataProvider: Lib.MetadataProvider;
  actions: SegmentActions | null;
  onFilter: (item: SegmentItem) => void;
};

/** A saved segment. Its details are its description and conditions. */
export const SegmentRow = ({
  segment,
  metadataProvider,
  actions,
  onFilter,
}: SegmentRowProps) => {
  const [isConfirmOpen, { open: openConfirm, close: closeConfirm }] =
    useDisclosure(false);
  const item: SegmentItem = { type: "segment", segmentId: segment.id };

  return (
    <>
      <SegmentItemRow
        item={item}
        name={segment.name}
        menuLabel={t`Segment actions`}
        menuItems={
          <>
            <FilterMenuItem onClick={() => onFilter(item)}>
              {t`Filter by this segment`}
            </FilterMenuItem>
            {actions !== null && (
              <>
                <Menu.Divider />
                <NewTabMenuItem to={actions.editUrl} icon="pencil">
                  {t`Edit in Data Studio`}
                </NewTabMenuItem>
                <NewTabMenuItem to={actions.revisionsUrl} icon="history">
                  {t`Revision history`}
                </NewTabMenuItem>
                <Menu.Item
                  c="feedback-negative"
                  leftSection={<Icon name="trash" />}
                  onClick={openConfirm}
                >
                  {t`Remove segment`}
                </Menu.Item>
              </>
            )}
          </>
        }
        renderDetails={() => (
          <SegmentConditions
            description={segment.description}
            query={Lib.fromJsQuery(metadataProvider, segment.definition)}
          />
        )}
      />
      {actions !== null && (
        <ConfirmModal
          title={t`Remove this segment?`}
          message={t`This segment will be permanently removed.`}
          opened={isConfirmOpen}
          confirmButtonText={t`Remove`}
          onClose={closeConfirm}
          onConfirm={async () => {
            await actions.onRemove();
            closeConfirm();
          }}
        />
      )}
    </>
  );
};

type NewTabMenuItemProps = {
  to: string;
  icon: IconName;
  children: ReactNode;
};

/** A menu link that opens in a new tab, so the analysis stays open. */
const NewTabMenuItem = ({ to, icon, children }: NewTabMenuItemProps) => (
  <Menu.Item
    component={Link}
    to={to}
    target="_blank"
    rel="noopener noreferrer"
    leftSection={<Icon name={icon} />}
  >
    {children}
  </Menu.Item>
);
