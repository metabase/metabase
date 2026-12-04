import { c, t } from "ttag";

import { PLUGIN_CACHING, PLUGIN_MODERATION } from "metabase/plugins";
import { Icon, Menu } from "metabase/ui";
import type Question from "metabase-lib/v1/Question";
import type { Card } from "metabase-types/api";

import type { AnalysisModalType } from "./types";

type ManageMenuItemsProps = {
  card: Card;
  question: Question;
  canDuplicate: boolean;
  onOpenModal: (modal: AnalysisModalType) => void;
};

export const ManageMenuItems = ({
  card,
  question,
  canDuplicate,
  onOpenModal,
}: ManageMenuItemsProps) => {
  const moderationItems = PLUGIN_MODERATION.useCardMenuItems(card);
  const canWrite = card.can_write;
  const canEditCaching =
    canWrite &&
    PLUGIN_CACHING.isGranularCachingEnabled() &&
    PLUGIN_CACHING.hasQuestionCacheSection(question);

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
              {t`Put in trash`}
            </Menu.Item>
          )}
        </>
      )}
    </>
  );
};
