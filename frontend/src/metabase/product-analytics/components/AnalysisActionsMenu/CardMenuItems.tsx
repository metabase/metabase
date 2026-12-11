import { t } from "ttag";
import _ from "underscore";

import {
  useCreateBookmarkMutation,
  useDeleteBookmarkMutation,
  useListBookmarksQuery,
} from "metabase/api";
import { canManageSubscriptions as canManageSubscriptionsSelector } from "metabase/current-user";
import { useQuestionFromCard } from "metabase/metadata-store";
import { QuestionAlertsMenuItem } from "metabase/notifications/NotificationsActionsMenu/QuestionAlertsMenuItem";
import { useSelector } from "metabase/redux";
import { Icon, Menu } from "metabase/ui";
import type { Card } from "metabase-types/api";

import { ShareSubmenu } from "./ShareSubmenu";
import type { AnalysisModalType } from "./types";

type CardMenuItemsProps = {
  card: Card;
  onOpenModal: (modal: AnalysisModalType) => void;
};

export const CardMenuItems = ({ card, onOpenModal }: CardMenuItemsProps) => {
  const question = useQuestionFromCard(card);
  const canManageSubscriptions = useSelector(canManageSubscriptionsSelector);
  const { data: bookmarks = [] } = useListBookmarksQuery();
  const [createBookmark] = useCreateBookmarkMutation();
  const [deleteBookmark] = useDeleteBookmarkMutation();
  const isBookmarked = bookmarks.some(
    (bookmark) => bookmark.type === "card" && bookmark.item_id === card.id,
  );
  const isDashboardQuestion = _.isNumber(card.dashboard_id);

  return (
    <>
      {!isDashboardQuestion && (
        <Menu.Item
          leftSection={<Icon name="add_to_dash" />}
          onClick={() => onOpenModal("add-to-dashboard")}
        >
          {t`Add to dashboard`}
        </Menu.Item>
      )}
      {canManageSubscriptions && (
        <QuestionAlertsMenuItem
          question={question}
          onClick={() => onOpenModal("alert")}
        />
      )}
      <Menu.Item
        leftSection={
          <Icon name={isBookmarked ? "bookmark_filled" : "bookmark"} />
        }
        onClick={() =>
          isBookmarked
            ? deleteBookmark({ id: card.id, type: "card" })
            : createBookmark({ id: card.id, type: "card" })
        }
      >
        {isBookmarked ? t`Remove from bookmarks` : t`Bookmark`}
      </Menu.Item>
      <ShareSubmenu card={card} onOpenModal={onOpenModal} />
    </>
  );
};
