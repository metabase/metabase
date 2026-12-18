import { useState } from "react";

import {
  AddPanel,
  NewCardMenu,
  // eslint-disable-next-line boundaries/element-types -- PROTOTYPE: the "Add" panel lives with the dashboard; to ship this it moves to a module that documents may use
} from "metabase/dashboard/components/AddCardSidebar/AddPanel";
import {
  createStandaloneMeasureCard,
  createStandaloneMetricCard,
  createStandaloneQuestionPartCard,
  getOriginQuestions,
  linkStandaloneCard,
  // eslint-disable-next-line boundaries/element-types -- PROTOTYPE: as above, for the cards that the panel makes
} from "metabase/dashboard/components/CardQuerySidebar";
import { useDispatch } from "metabase/redux";
import { buildDraftCard } from "metabase/rich_text_editing/tiptap/extensions/shared/draft-card";
import type { CardId, QuestionDashboardCard } from "metabase-types/api";

import {
  closeSidebar,
  createDraftCard,
  generateDraftCardId,
} from "../documents.slice";

import { getDraftChanges } from "./DocumentCardPanel";
import { DocumentEditorHostProvider } from "./Editor/DocumentEditorHost";
import { useNewQuestionOptions } from "./Editor/use-new-question-options";
import { CreateNativeQuestionModal } from "./editor-extensions/CardEmbed/modals/CreateNativeQuestionModal";
import { CreateStructuredQuestionModal } from "./editor-extensions/CardEmbed/modals/CreateStructuredQuestionModal";

/**
 * PROTOTYPE (Version D): the dashboard's "Add" panel, in a document ("Add chart"). A click adds a
 * chart to the document, and the panel stays open to add more. A question is
 * embedded as it is saved; a metric, a measure, or one part of a question, becomes a new question
 * that saving the document saves.
 */
export function DocumentAddPanel({
  onAddCard,
}: {
  onAddCard: (cardId: CardId) => void;
}) {
  const dispatch = useDispatch();
  const [newQuestionType, setNewQuestionType] = useState<
    "notebook" | "native" | null
  >(null);
  const newQuestionTypes = useNewQuestionOptions().map(({ value }) => value);

  const addStandaloneCard = (dashcard: QuestionDashboardCard | null) => {
    const changes = dashcard && getDraftChanges(dashcard);
    if (dashcard == null || changes == null) {
      return;
    }
    const { card, visualization_settings: settings } = dashcard;
    const draftId = generateDraftCardId();
    dispatch(
      createDraftCard({
        originalCard: buildDraftCard({
          id: draftId,
          // as on a dashboard, part of a question is titled as the question
          name: getOriginQuestions(settings)[0]?.name ?? card.name,
          display: card.display,
          dataset_query: card.dataset_query,
          visualization_settings: {},
        }),
        modifiedData: changes,
        draftId,
      }),
    );
    linkStandaloneCard(draftId, dashcard.id);
    onAddCard(draftId);
  };

  const closeModal = () => setNewQuestionType(null);

  return (
    <DocumentEditorHostProvider>
      <AddPanel
        isDraggable={false}
        newButton={
          newQuestionTypes.includes("notebook") && (
            <NewCardMenu
              onNewQuestion={() => setNewQuestionType("notebook")}
              onNewSql={
                newQuestionTypes.includes("native")
                  ? () => setNewQuestionType("native")
                  : undefined
              }
            />
          )
        }
        onAdd={onAddCard}
        onAddMetric={async (metricId) => {
          const dashcard = await dispatch(createStandaloneMetricCard(metricId));
          if (dashcard != null) {
            addStandaloneCard(dashcard);
          } else {
            onAddCard(metricId);
          }
        }}
        onAddMeasure={async (measure) =>
          addStandaloneCard(
            await dispatch(createStandaloneMeasureCard(measure)),
          )
        }
        onAddPart={async (added) =>
          addStandaloneCard(
            await dispatch(createStandaloneQuestionPartCard(added)),
          )
        }
        onClose={() => dispatch(closeSidebar())}
      />
      {newQuestionType === "notebook" && (
        <CreateStructuredQuestionModal
          onSave={onAddCard}
          onClose={closeModal}
        />
      )}
      {newQuestionType === "native" && (
        <CreateNativeQuestionModal onSave={onAddCard} onClose={closeModal} />
      )}
    </DocumentEditorHostProvider>
  );
}
