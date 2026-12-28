import { t } from "ttag";

import { AddToDashSelectDashModal } from "metabase/common/components/Pickers/AddToDashSelectDashModal";
import { useToast } from "metabase/common/hooks";
import { QuestionPublicLinkPopover } from "metabase/embedding/components/QuestionPublicLinkPopover/QuestionPublicLinkPopover";
import { InviteToViewModal } from "metabase/embedding/components/SharingMenu/InviteToViewModal";
import { useQuestionFromCard } from "metabase/metadata-store";
import { QuestionAlertListModal } from "metabase/notifications/modals/QuestionAlertListModal";
import { PLUGIN_CACHING } from "metabase/plugins";
import { ArchiveCardModal } from "metabase/questions/components/ArchiveCardModal";
import { CardCopyModal } from "metabase/questions/components/CardCopyModal";
import { MoveCardModal } from "metabase/questions/components/MoveCardModal";
import { useNavigate } from "metabase/router";
import { Box } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { Card } from "metabase-types/api";

import { AnalysisInfoSidesheet } from "../AnalysisInfoSidesheet";

import type { AnalysisModalType } from "./types";

type AnalysisModalProps = {
  card: Card;
  modal: AnalysisModalType;
  canRevert: boolean;
  onReverted: () => void;
  onClose: () => void;
};

export const AnalysisModal = ({
  card,
  modal,
  canRevert,
  onReverted,
  onClose,
}: AnalysisModalProps) => {
  const navigate = useNavigate();
  const [sendToast] = useToast();
  const question = useQuestionFromCard(card);

  switch (modal) {
    case "info":
      return (
        <AnalysisInfoSidesheet
          card={card}
          canRevert={canRevert}
          onReverted={onReverted}
          onClose={onClose}
        />
      );
    case "add-to-dashboard":
      return (
        <AddToDashSelectDashModal
          card={card}
          onClose={onClose}
          onChangeLocation={navigate}
        />
      );
    case "alert":
      return (
        <QuestionAlertListModal
          question={question}
          visualizationSettings={card.visualization_settings}
          onClose={onClose}
        />
      );
    case "caching":
      return (
        <PLUGIN_CACHING.MetricCachingModal
          cardId={card.id}
          cardName={card.name}
          targetModel="product-analysis"
          onClose={onClose}
        />
      );
    case "move":
      return <MoveCardModal card={card} onClose={onClose} />;
    case "copy":
      return (
        <CardCopyModal
          card={card}
          onCopy={(copy) => {
            sendToast({ message: t`Analysis duplicated`, icon: "check" });
            navigate(Urls.productAnalysis(copy.id));
          }}
          onClose={onClose}
        />
      );
    case "archive":
      return <ArchiveCardModal card={card} onClose={onClose} />;
    case "invite":
      return (
        <InviteToViewModal
          title={t`Invite someone to view this analysis`}
          shareUrl={Urls.productAnalysis(card.id, { includeSiteUrl: true })}
          triggeredFrom="question"
          inviteTarget={{ type: "question", id: card.id, name: card.name }}
          inviteTargetAccessCopy={{
            sectionLabel: t`Can view this analysis`,
            warningMessage: t`None of the selected groups can view this analysis, so this person won't be able to see it.`,
          }}
          onClose={onClose}
        />
      );
    case "public-link":
      return (
        <QuestionPublicLinkPopover
          question={question}
          target={<Box h="2rem" />}
          isOpen
          onClose={onClose}
        />
      );
  }
};
