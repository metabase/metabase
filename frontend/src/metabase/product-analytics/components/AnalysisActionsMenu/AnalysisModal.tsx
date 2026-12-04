import { t } from "ttag";

import { AddToDashSelectDashModal } from "metabase/common/components/Pickers/AddToDashSelectDashModal";
import { InviteToViewModal } from "metabase/embedding/components/SharingMenu/InviteToViewModal";
import { QuestionAlertListModal } from "metabase/notifications/modals/QuestionAlertListModal";
import { PLUGIN_CACHING } from "metabase/plugins";
import { ArchiveCardModal } from "metabase/questions/components/ArchiveCardModal";
import { CardCopyModal } from "metabase/questions/components/CardCopyModal";
import { MoveCardModal } from "metabase/questions/components/MoveCardModal";
import { useNavigate } from "metabase/router";
import * as Urls from "metabase/urls";
import type Question from "metabase-lib/v1/Question";
import type { Card } from "metabase-types/api";

import { AnalysisInfoSidesheet } from "../AnalysisInfoSidesheet";

import type { AnalysisModalType } from "./types";

type AnalysisModalProps = {
  card: Card;
  question: Question;
  modal: Exclude<AnalysisModalType, "public-link">;
  shareUrl: string;
  onReverted: () => void;
  onClose: () => void;
};

export const AnalysisModal = ({
  card,
  question,
  modal,
  shareUrl,
  onReverted,
  onClose,
}: AnalysisModalProps) => {
  const navigate = useNavigate();

  switch (modal) {
    case "info":
      return (
        <AnalysisInfoSidesheet
          card={card}
          question={question}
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
          targetModel="question"
          onClose={onClose}
        />
      );
    case "move":
      return <MoveCardModal card={card} onClose={onClose} />;
    case "copy":
      return (
        <CardCopyModal
          card={card}
          onCopy={(copy) => navigate(Urls.productAnalysis(copy.id))}
          onClose={onClose}
        />
      );
    case "archive":
      return <ArchiveCardModal card={card} onClose={onClose} />;
    case "invite":
      return (
        <InviteToViewModal
          title={t`Invite someone to view this analysis`}
          shareUrl={shareUrl}
          triggeredFrom="question"
          inviteTarget={{ type: "question", id: card.id, name: card.name }}
          onClose={onClose}
        />
      );
  }
};
