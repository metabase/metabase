import { c, t } from "ttag";

import { PLUGIN_CACHING, PLUGIN_CONTENT_VERIFICATION } from "metabase/plugins";
import { Icon, Menu } from "metabase/ui";
import * as Lib from "metabase-lib";
import type { Card } from "metabase-types/api";

import type { AnalysisModalType } from "./types";

type ManageMenuItemsProps = {
  card: Card;
  eventQuery: Lib.Query | undefined;
  onOpenModal: (modal: AnalysisModalType) => void;
};

export const ManageMenuItems = ({
  card,
  eventQuery,
  onOpenModal,
}: ManageMenuItemsProps) => {
  const moderationItems = PLUGIN_CONTENT_VERIFICATION.useCardMenuItems(card);
  const canWrite = card.can_write;
  const canDuplicate =
    eventQuery !== undefined && Lib.queryDisplayInfo(eventQuery).isEditable;
  const canEditCaching = canWrite && PLUGIN_CACHING.isGranularCachingEnabled();

  return (
    <>
      {(moderationItems.length > 0 || canEditCaching) && (
        <>
          <Menu.Divider />
          {moderationItems}
          {canEditCaching && (
            <Menu.Item
              leftSection={<Icon name="sync" />}
              onClick={() => onOpenModal("caching")}
            >
              {t`Caching`}
            </Menu.Item>
          )}
        </>
      )}
      {(canWrite || canDuplicate) && (
        <>
          <Menu.Divider />
          {canWrite && (
            <Menu.Item
              leftSection={<Icon name="move" />}
              onClick={() => onOpenModal("move")}
            >
              {c("A verb, not a noun").t`Move`}
            </Menu.Item>
          )}
          {canDuplicate && (
            <Menu.Item
              leftSection={<Icon name="clone" />}
              onClick={() => onOpenModal("copy")}
            >
              {c("A verb, not a noun").t`Duplicate`}
            </Menu.Item>
          )}
          {canWrite && (
            <Menu.Item
              leftSection={<Icon name="trash" />}
              onClick={() => onOpenModal("archive")}
            >
              {t`Move to trash`}
            </Menu.Item>
          )}
        </>
      )}
    </>
  );
};
