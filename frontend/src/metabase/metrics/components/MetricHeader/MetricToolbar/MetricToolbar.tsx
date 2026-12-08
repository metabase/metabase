import { useState } from "react";
import { c, t } from "ttag";

import {
  useCreateBookmarkMutation,
  useDeleteBookmarkMutation,
  useListBookmarksQuery,
  useListNotificationsQuery,
} from "metabase/api";
import { isLibraryRootOrSubCollection } from "metabase/common/collections/utils";
import { AddToDashSelectDashModal } from "metabase/common/components/Pickers/AddToDashSelectDashModal";
import { MoreMenuButton } from "metabase/common/data-studio/components/MoreMenuButton";
import { canAccessDataStudio as canAccessDataStudioSelector } from "metabase/common/data-studio/selectors";
import type { MetricUrls } from "metabase/common/metrics/types";
import { canManageSubscriptions as canManageSubscriptionsSelector } from "metabase/current-user";
import {
  useMetadataProvider,
  useQuestionFromCard,
} from "metabase/metadata-store";
import { QuestionAlertListModal } from "metabase/notifications/modals/QuestionAlertListModal";
import {
  PLUGIN_AUDIT,
  PLUGIN_CACHING,
  PLUGIN_CONTENT_VERIFICATION,
} from "metabase/plugins";
import { ArchiveCardModal } from "metabase/questions/components/ArchiveCardModal";
import { CardCopyModal } from "metabase/questions/components/CardCopyModal";
import { MoveCardModal } from "metabase/questions/components/MoveCardModal";
import { useDispatch, useSelector } from "metabase/redux";
import { openUrl } from "metabase/redux/app";
import { useNavigate } from "metabase/router";
import { Icon, Menu } from "metabase/ui";
import * as Urls from "metabase/urls";
import * as Lib from "metabase-lib";
import type { Card } from "metabase-types/api";

type MetricModalType =
  | "move"
  | "copy"
  | "archive"
  | "add-to-dashboard"
  | "alert"
  | "caching";

interface MetricToolbarProps {
  card: Card;
  urls: MetricUrls;
  showDataStudioLink: boolean;
}

export function MetricToolbar({
  card,
  urls,
  showDataStudioLink,
}: MetricToolbarProps) {
  const [modalType, setModalType] = useState<MetricModalType>();

  return (
    <>
      <MetricToolbarButtons
        card={card}
        showDataStudioLink={showDataStudioLink}
        onOpenModal={setModalType}
      />
      {modalType != null && (
        <MetricModal
          card={card}
          urls={urls}
          modalType={modalType}
          onClose={() => setModalType(undefined)}
        />
      )}
    </>
  );
}

interface MetricToolbarButtonsProps {
  card: Card;
  showDataStudioLink: boolean;
  onOpenModal: (modalType: MetricModalType) => void;
}

function MetricToolbarButtons({
  card,
  showDataStudioLink: showDataStudioLinkProp,
  onOpenModal,
}: MetricToolbarButtonsProps) {
  const metadataProvider = useMetadataProvider(card.dataset_query.database);
  const question = useQuestionFromCard(card);
  const canManageSubscriptions = useSelector(canManageSubscriptionsSelector);
  const { data: bookmarks = [] } = useListBookmarksQuery();
  const { data: questionNotifications, isLoading: isNotificationsLoading } =
    useListNotificationsQuery({
      card_id: card.id,
      include_inactive: false,
    });
  const [createBookmark] = useCreateBookmarkMutation();
  const [deleteBookmark] = useDeleteBookmarkMutation();
  const moderationMenuItems =
    PLUGIN_CONTENT_VERIFICATION.useCardMenuItems(card);
  const query = Lib.fromJsQuery(metadataProvider, card.dataset_query);
  const queryInfo = Lib.queryDisplayInfo(query);

  const isBookmarked = bookmarks.some(
    (bookmark) => bookmark.type === "card" && bookmark.item_id === card.id,
  );

  const dispatch = useDispatch();

  const canAccessDataStudio = useSelector(canAccessDataStudioSelector);

  const showDataStudioLink =
    showDataStudioLinkProp &&
    isLibraryRootOrSubCollection({ type: card.collection?.type }) &&
    canAccessDataStudio;

  const isCacheableQuestion =
    card.can_write &&
    PLUGIN_CACHING.isGranularCachingEnabled() &&
    PLUGIN_CACHING.hasQuestionCacheSection(question);

  return (
    <Menu>
      <Menu.Target>
        <MoreMenuButton aria-label={t`More options`} />
      </Menu.Target>
      <Menu.Dropdown>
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
        {moderationMenuItems}
        {card.can_write && (
          <Menu.Item
            leftSection={<Icon name="move" />}
            onClick={() => onOpenModal("move")}
          >
            {c("A verb, not a noun").t`Move`}
          </Menu.Item>
        )}
        {queryInfo.isEditable && (
          <Menu.Item
            leftSection={<Icon name="clone" />}
            onClick={() => onOpenModal("copy")}
          >
            {c("A verb, not a noun").t`Duplicate`}
          </Menu.Item>
        )}

        <Menu.Divider role="separator" />

        <Menu.Item
          leftSection={<Icon name="add_to_dash" />}
          onClick={() => onOpenModal("add-to-dashboard")}
        >
          {t`Add to a dashboard`}
        </Menu.Item>
        {canManageSubscriptions && (
          <Menu.Item
            leftSection={<Icon name="alert" />}
            disabled={isNotificationsLoading}
            onClick={() => onOpenModal("alert")}
          >
            {questionNotifications?.length
              ? t`Edit alerts`
              : t`Create an alert`}
          </Menu.Item>
        )}

        {isCacheableQuestion && (
          <>
            <Menu.Divider role="separator" />
            <Menu.Item
              leftSection={<Icon name="sync" />}
              onClick={() => onOpenModal("caching")}
            >
              {t`Caching`}
            </Menu.Item>
          </>
        )}

        {showDataStudioLink && (
          <>
            <Menu.Divider role="separator" />
            <Menu.Item
              leftSection={<Icon name="grid_bordered" />}
              onClick={() => dispatch(openUrl(Urls.dataStudioMetric(card.id)))}
            >
              {t`Open in Data Studio`}
            </Menu.Item>
          </>
        )}
        <PLUGIN_AUDIT.InsightsMenuItem
          card={card}
          label={t`Metric usage analytics`}
          iconName="pie_slice"
          withDivider={!showDataStudioLink}
        />

        {card.can_write && (
          <>
            <Menu.Divider role="separator" />
            <Menu.Item
              leftSection={<Icon name="trash" />}
              onClick={() => onOpenModal("archive")}
            >
              {t`Move to trash`}
            </Menu.Item>
          </>
        )}
      </Menu.Dropdown>
    </Menu>
  );
}

interface MetricModalProps {
  card: Card;
  urls: MetricUrls;
  modalType: MetricModalType;
  onClose: () => void;
}

function MetricModal({ card, urls, modalType, onClose }: MetricModalProps) {
  const navigate = useNavigate();
  const question = useQuestionFromCard(card);

  const handleCopy = (newCard: Card) => {
    navigate(urls.about(newCard.id));
  };

  switch (modalType) {
    case "move":
      return <MoveCardModal card={card} onClose={onClose} />;
    case "copy":
      return (
        <CardCopyModal card={card} onCopy={handleCopy} onClose={onClose} />
      );
    case "archive":
      return <ArchiveCardModal card={card} onClose={onClose} />;
    case "add-to-dashboard":
      return (
        <AddToDashSelectDashModal
          card={card}
          onClose={onClose}
          onChangeLocation={(location) => navigate(location)}
        />
      );
    case "alert":
      return <QuestionAlertListModal question={question} onClose={onClose} />;
    case "caching":
      return (
        <PLUGIN_CACHING.MetricCachingModal
          cardId={card.id}
          cardName={card.name}
          onClose={onClose}
        />
      );
    default:
      return null;
  }
}
