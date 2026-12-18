import { t } from "ttag";

import { ForwardRefLink } from "metabase/common/components/Link";
import { QuestionDownloadWidget } from "metabase/common/components/QuestionDownloadWidget";
import { canDownloadResults } from "metabase/common/utils/dataset";
import {
  PROTOTYPE_VERSION,
  isVersionCOrLater,
  usePrototypeSetting,
} from "metabase/prototype";
import { Icon, Menu } from "metabase/ui";
import { isWithinIframe } from "metabase/utils/iframe";
import type Question from "metabase-lib/v1/Question";
import type { Dataset } from "metabase-types/api";

export interface CardEmbedMenuContext {
  canWrite: boolean;
  dataset: Dataset | undefined;
  question: Question | undefined;
  isNativeQuestion: boolean | undefined;
  commentsPath: string;
  hasUnsavedChanges: boolean;
  isStatic: boolean;
}

export interface CardEmbedMenuActions {
  handleDownload: (opts: {
    type: string;
    enableFormatting: boolean;
    enablePivot: boolean;
  }) => Promise<void>;
  handleEditVisualizationSettings: () => void;
  /** PROTOTYPE: opens the card panel on the chart ("Edit", in Version B) */
  handleEditCard?: () => void;
  shouldShowTimelineEventsMenu?: boolean;
  handleEditTimelineEvents?: () => void;
  setIsModifyModalOpen: (open: boolean) => void;
  handleReplaceQuestion: () => void;
  handleRemoveNode: () => void;
  handleAddSupportingText?: () => void;
}

export interface CardEmbedMenuState {
  menuView: string | null;
  setMenuView: (view: string | null) => void;
  isDownloadingData: boolean;
}

export type CardEmbedMenuDropdownProps = CardEmbedMenuContext &
  CardEmbedMenuActions &
  CardEmbedMenuState;
export const CardEmbedMenuDropdown = ({
  // Context
  canWrite,
  dataset,
  question,
  isNativeQuestion,
  commentsPath,
  hasUnsavedChanges,
  isStatic,
  shouldShowTimelineEventsMenu,
  // Actions
  handleDownload,
  handleEditVisualizationSettings,
  handleEditCard,
  handleEditTimelineEvents,
  setIsModifyModalOpen,
  handleReplaceQuestion,
  handleRemoveNode,
  handleAddSupportingText,
  // State
  menuView,
  setMenuView,
  isDownloadingData,
}: CardEmbedMenuDropdownProps) => {
  // PROTOTYPE: in Version B, "Edit" opens the card panel, in place of "Edit Visualization" and
  // "Edit Query"
  const [prototypeVersion] = usePrototypeSetting(PROTOTYPE_VERSION);
  const hasCardPanel =
    (prototypeVersion === "b" ||
      isVersionCOrLater(prototypeVersion) ||
      prototypeVersion === "d" ||
      prototypeVersion === "e") &&
    handleEditCard != null;

  if (menuView === "downloads" && question && dataset) {
    return (
      <QuestionDownloadWidget
        question={question}
        result={dataset}
        onDownload={async (opts) => {
          setMenuView(null);

          await handleDownload(opts);
        }}
      />
    );
  }

  return (
    <>
      {!isWithinIframe() && canWrite && (
        <Menu.Item
          leftSection={<Icon name="add_comment" size={14} />}
          component={ForwardRefLink}
          to={commentsPath}
          onClick={(e) => {
            if (!commentsPath || hasUnsavedChanges) {
              e.preventDefault();
            }
          }}
          disabled={!commentsPath || hasUnsavedChanges}
        >
          {t`Comment`}
        </Menu.Item>
      )}
      <Menu.Item
        onClick={handleAddSupportingText}
        disabled={!canWrite || !handleAddSupportingText}
        leftSection={<Icon name="add_list" size={14} />}
      >
        {t`Add supporting text`}
      </Menu.Item>
      {hasCardPanel ? (
        <Menu.Item
          onClick={handleEditCard}
          leftSection={<Icon name="pencil" size={14} />}
          disabled={!canWrite}
        >
          {t`Edit`}
        </Menu.Item>
      ) : (
        <Menu.Item
          onClick={handleEditVisualizationSettings}
          leftSection={<Icon name="palette" size={14} />}
          disabled={!canWrite}
        >
          {t`Edit Visualization`}
        </Menu.Item>
      )}
      {shouldShowTimelineEventsMenu && (
        <Menu.Item
          leftSection={<Icon name="calendar" size={14} />}
          onClick={handleEditTimelineEvents}
          disabled={!canWrite}
        >
          {t`Events`}
        </Menu.Item>
      )}
      {!isStatic && !hasCardPanel && (
        <Menu.Item
          onClick={() => setIsModifyModalOpen(true)}
          leftSection={
            <Icon name={isNativeQuestion ? "sql" : "notebook"} size={14} />
          }
          disabled={!canWrite}
        >
          {t`Edit Query`}
        </Menu.Item>
      )}
      {!isStatic && (
        <Menu.Item
          onClick={handleReplaceQuestion}
          leftSection={<Icon name="refresh" size={14} />}
          disabled={!canWrite}
        >
          {t`Replace`}
        </Menu.Item>
      )}
      {!isStatic && canDownloadResults(dataset) && (
        <Menu.Item
          leftSection={<Icon name="download" aria-hidden />}
          aria-label={isDownloadingData ? t`Downloading…` : t`Download results`}
          disabled={isDownloadingData}
          closeMenuOnClick={false}
          onClick={() => {
            setMenuView("downloads");
          }}
        >
          {isDownloadingData ? t`Downloading…` : t`Download results`}
        </Menu.Item>
      )}
      <Menu.Item
        onClick={handleRemoveNode}
        leftSection={<Icon name="trash" size={14} />}
        disabled={!canWrite}
      >
        {t`Remove Chart`}
      </Menu.Item>
    </>
  );
};
