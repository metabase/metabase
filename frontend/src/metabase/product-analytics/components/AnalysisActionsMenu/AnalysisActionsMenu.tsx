import { useState } from "react";
import { t } from "ttag";

import { ToolbarButton } from "metabase/common/components/ToolbarButton";
import { canDownloadResults } from "metabase/common/utils/dataset";
import { useQuestionFromCard } from "metabase/metadata-store";
import { Flex, Icon, Menu } from "metabase/ui";
import type * as Lib from "metabase-lib";
import type { Card, Dataset, RawSeries } from "metabase-types/api";

import { useAddToDashboardToast } from "../../use-add-to-dashboard-toast";

import { AnalysisModal } from "./AnalysisModal";
import { CardMenuItems } from "./CardMenuItems";
import { ManageMenuItems } from "./ManageMenuItems";
import { DownloadOptions, ResultMenuItems } from "./ResultMenuItems";
import type { AnalysisModalType } from "./types";

type AnalysisActionsMenuProps = {
  savedCard: Card | undefined;
  rawSeries: RawSeries | null;
  dataset: Dataset | undefined;
  /** The event table's query, once it's known. */
  eventQuery: Lib.Query | undefined;
  canRevert: boolean;
  onReverted: () => void;
};

export const AnalysisActionsMenu = ({
  savedCard,
  rawSeries,
  dataset,
  eventQuery,
  canRevert,
  onReverted,
}: AnalysisActionsMenuProps) => {
  const [isOpen, setIsOpen] = useState(false);
  const [isDownloading, setIsDownloading] = useState(false);
  const [modal, setModal] = useState<AnalysisModalType>();
  const { isPickerOpen, closePicker } = useAddToDashboardToast();
  const resultQuestion = useQuestionFromCard(rawSeries?.[0].card);

  const result =
    resultQuestion !== undefined &&
    dataset !== undefined &&
    canDownloadResults(dataset)
      ? { question: resultQuestion, dataset }
      : undefined;
  const activeCard =
    savedCard !== undefined && !savedCard.archived ? savedCard : undefined;
  const shownModal = modal ?? (isPickerOpen ? "add-to-dashboard" : undefined);
  const label = t`More options`;

  const handleOpenChange = (isOpen: boolean) => {
    setIsOpen(isOpen);
    if (!isOpen) {
      setIsDownloading(false);
    }
  };
  const closeModal = () => {
    setModal(undefined);
    closePicker();
  };

  return (
    <Flex>
      <Menu position="bottom-end" opened={isOpen} onChange={handleOpenChange}>
        <Menu.Target>
          <div>
            <ToolbarButton
              icon="ellipsis"
              aria-label={label}
              tooltipLabel={label}
            />
          </div>
        </Menu.Target>
        <Menu.Dropdown>
          {isDownloading && result !== undefined ? (
            <DownloadOptions
              result={result}
              onDownload={() => handleOpenChange(false)}
            />
          ) : (
            <>
              {savedCard !== undefined && (
                <>
                  <Menu.Item
                    leftSection={<Icon name="info" />}
                    onClick={() => setModal("info")}
                  >
                    {t`More info`}
                  </Menu.Item>
                  <Menu.Divider />
                </>
              )}
              {activeCard !== undefined && (
                <CardMenuItems card={activeCard} onOpenModal={setModal} />
              )}
              <ResultMenuItems
                result={result}
                onStartDownload={() => setIsDownloading(true)}
              />
              {activeCard !== undefined && (
                <ManageMenuItems
                  card={activeCard}
                  eventQuery={eventQuery}
                  onOpenModal={setModal}
                />
              )}
            </>
          )}
        </Menu.Dropdown>
      </Menu>
      {savedCard !== undefined && shownModal !== undefined && (
        <AnalysisModal
          card={savedCard}
          modal={shownModal}
          canRevert={canRevert}
          onReverted={onReverted}
          onClose={closeModal}
        />
      )}
    </Flex>
  );
};
