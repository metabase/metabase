import { useState } from "react";
import { t } from "ttag";

import { ToolbarButton } from "metabase/common/components/ToolbarButton";
import { QuestionPublicLinkPopover } from "metabase/embedding/components/QuestionPublicLinkPopover/QuestionPublicLinkPopover";
import { useQuestionFromCard } from "metabase/metadata-store";
import { useSetting } from "metabase/settings";
import { Box, Flex, Icon, Menu } from "metabase/ui";
import * as Urls from "metabase/urls";
import * as Lib from "metabase-lib";
import type { Card, Dataset, RawSeries } from "metabase-types/api";

import { AnalysisModal } from "./AnalysisModal";
import { CardMenuItems } from "./CardMenuItems";
import { ManageMenuItems } from "./ManageMenuItems";
import { DownloadOptions, ResultMenuItems } from "./ResultMenuItems";
import type { AnalysisModalType } from "./types";

type AnalysisActionsMenuProps = {
  savedCard: Card | undefined;
  rawSeries: RawSeries | null;
  dataset: Dataset | undefined;
  baseQuery: Lib.Query | undefined;
  onReverted: () => void;
};

export const AnalysisActionsMenu = ({
  savedCard,
  rawSeries,
  dataset,
  baseQuery,
  onReverted,
}: AnalysisActionsMenuProps) => {
  const [isOpen, setIsOpen] = useState(false);
  const [isDownloading, setIsDownloading] = useState(false);
  const [modal, setModal] = useState<AnalysisModalType>();
  const savedQuestion = useQuestionFromCard(savedCard);
  const resultQuestion = useQuestionFromCard(rawSeries?.[0].card);
  const siteUrl = useSetting("site-url");

  const result =
    resultQuestion !== undefined && dataset !== undefined
      ? { question: resultQuestion, dataset }
      : undefined;
  const saved =
    savedCard !== undefined && savedQuestion !== undefined
      ? { card: savedCard, question: savedQuestion }
      : undefined;
  const active =
    saved !== undefined && !saved.card.archived ? saved : undefined;
  const shareUrl =
    savedCard !== undefined
      ? `${siteUrl}${Urls.productAnalysis(savedCard.id)}`
      : "";
  // The stored query is generated, so the base query says whether the user
  // can query the event table.
  const canDuplicate =
    baseQuery !== undefined && Lib.queryDisplayInfo(baseQuery).isEditable;
  const label = t`More options`;

  const handleOpenChange = (isOpen: boolean) => {
    setIsOpen(isOpen);
    if (!isOpen) {
      setIsDownloading(false);
    }
  };
  const closeModal = () => setModal(undefined);

  return (
    // No gap, so that the public link popover opens under the button.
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
              {saved !== undefined && (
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
              {active !== undefined && (
                <CardMenuItems
                  card={active.card}
                  question={active.question}
                  shareUrl={shareUrl}
                  onOpenModal={setModal}
                />
              )}
              <ResultMenuItems
                result={result}
                onStartDownload={() => setIsDownloading(true)}
              />
              {active !== undefined && (
                <ManageMenuItems
                  card={active.card}
                  question={active.question}
                  canDuplicate={canDuplicate}
                  onOpenModal={setModal}
                />
              )}
            </>
          )}
        </Menu.Dropdown>
      </Menu>
      {saved !== undefined && modal === "public-link" && (
        <QuestionPublicLinkPopover
          question={saved.question}
          target={<Box h="2rem" />}
          isOpen
          onClose={closeModal}
        />
      )}
      {saved !== undefined &&
        modal !== undefined &&
        modal !== "public-link" && (
          <AnalysisModal
            card={saved.card}
            question={saved.question}
            modal={modal}
            shareUrl={shareUrl}
            onReverted={onReverted}
            onClose={closeModal}
          />
        )}
    </Flex>
  );
};
