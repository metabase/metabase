import { type ReactNode, useMemo, useState } from "react";
import { t } from "ttag";
import _ from "underscore";

import { selectQuestionFromCard } from "metabase/metadata-store";
import { Notebook } from "metabase/querying/notebook/components/Notebook";
import { useDispatch, useSelector, useStore } from "metabase/redux";
import { useEditorHost } from "metabase/rich_text_editing/tiptap/EditorHost";
import { getSetting } from "metabase/settings";
import { Box, Button, Flex, Modal } from "metabase/ui";
import * as Lib from "metabase-lib";
import Question from "metabase-lib/v1/Question";

import S from "./CreateStructuredQuestionModal.module.css";
import type { QueryEditorVariant } from "./NativeQueryModal";

interface CreateQuestionModalProps {
  onSave: (id: number, name: string) => void;
  onClose: () => void;
  variant?: QueryEditorVariant;
}

export const CreateStructuredQuestionModal = ({
  onSave,
  onClose,
  variant = "modal",
}: CreateQuestionModalProps) => {
  const store = useStore();
  const dispatch = useDispatch();
  const host = useEditorHost();

  const [modifiedQuestion, setModifiedQuestion] = useState<Question>(() =>
    Question.create(),
  );

  const reportTimezone = useSelector((state) =>
    getSetting(state, "report-timezone-long"),
  );

  const canSave = useMemo(
    () => Lib.canSave(modifiedQuestion.query(), modifiedQuestion.type()),
    [modifiedQuestion],
  );

  const handleUpdateQuestion = async (newQuestion: Question) => {
    const currentDependencies = modifiedQuestion
      ? Lib.dependentMetadata(
          modifiedQuestion.query(),
          modifiedQuestion.id(),
          modifiedQuestion.type(),
        )
      : [];

    const nextDependencies = Lib.dependentMetadata(
      newQuestion.query(),
      newQuestion.id(),
      newQuestion.type(),
    );

    if (!_.isEqual(currentDependencies, nextDependencies)) {
      await dispatch(
        host.actions.loadMetadataForDocumentCard(newQuestion.card()),
      );
      const questionWithFreshMetadata = selectQuestionFromCard(
        store.getState(),
        newQuestion.card(),
      );
      setModifiedQuestion(questionWithFreshMetadata);
    } else {
      setModifiedQuestion(newQuestion);
    }
  };

  const handleSaveStructuredQuestion = async () => {
    try {
      const name =
        modifiedQuestion.displayName() ||
        modifiedQuestion.generateQueryDescription() ||
        "";

      const dataset_query = modifiedQuestion.datasetQuery();

      const questionWithDefaultDisplay = modifiedQuestion.setDefaultDisplay();

      const modifiedData = {
        name,
        database_id: dataset_query.database || undefined,
        dataset_query: dataset_query,
        display: questionWithDefaultDisplay.display(),
        settings: questionWithDefaultDisplay.settings(),
        visualization_settings:
          questionWithDefaultDisplay.card().visualization_settings ?? {},
      };
      const newCardId = host.actions.generateDraftCardId();

      dispatch(
        host.actions.createDraftCard({
          originalCard: undefined,
          modifiedData,
          draftId: newCardId,
        }),
      );

      onSave(newCardId, name);
      if (variant === "modal") {
        onClose();
      }
    } catch (error) {
      console.error("Failed to save modified question:", error);
    }
  };

  return (
    <StructuredQuestionFrame variant={variant} onClose={onClose}>
      <Box
        h={variant === "modal" ? "70vh" : undefined}
        className={S.notebookContainer}
      >
        <Notebook
          question={modifiedQuestion}
          isDirty={true}
          isRunnable={true}
          isResultDirty={true}
          reportTimezone={reportTimezone}
          hasVisualizeButton={false}
          updateQuestion={handleUpdateQuestion}
        />
      </Box>
      <Flex mt="xl" justify="flex-end" gap="0.5rem">
        <Button variant="subtle" color="neutral" onClick={onClose}>
          {t`Cancel`}
        </Button>
        <Button
          variant="filled"
          disabled={!canSave}
          onClick={handleSaveStructuredQuestion}
        >
          {t`Save and use`}
        </Button>
      </Flex>
    </StructuredQuestionFrame>
  );
};

const StructuredQuestionFrame = ({
  variant,
  onClose,
  children,
}: {
  variant: QueryEditorVariant;
  onClose: () => void;
  children: ReactNode;
}) =>
  variant === "inline" ? (
    <Box className={S.inlineFrame}>{children}</Box>
  ) : (
    <Modal
      opened
      onClose={onClose}
      size="80%"
      title={t`Create new question`}
      padding="xl"
      classNames={{ content: S.modalContent, body: S.modalBody }}
    >
      {children}
    </Modal>
  );
