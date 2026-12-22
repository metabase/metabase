import { useEffect, useMemo, useState } from "react";
import { t } from "ttag";
import _ from "underscore";

import {
  selectQuestionFromCard,
  useQuestionFromCardBuilder,
} from "metabase/metadata-store";
import { Notebook } from "metabase/querying/notebook/components/Notebook";
import { getRequiredFilterState } from "metabase/querying/required-filter";
import { useDispatch, useSelector, useStore } from "metabase/redux";
import { useEditorHost } from "metabase/rich_text_editing/tiptap/EditorHost";
import { getSetting } from "metabase/settings";
import { Box, Button, Flex, Modal, Text } from "metabase/ui";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type { Card } from "metabase-types/api";

import S from "./ModifyQuestionModal.module.css";

interface ModifyQuestionModalProps {
  card: Card;
  isOpen: boolean;
  onClose: () => void;
  onSave: (result: { card_id: number }) => void;
}

export const ModifyQuestionModal = ({
  card,
  isOpen,
  onClose,
  onSave,
}: ModifyQuestionModalProps) => {
  const store = useStore();
  const dispatch = useDispatch();
  const host = useEditorHost();
  const buildQuestion = useQuestionFromCardBuilder();
  const reportTimezone = useSelector((state) =>
    getSetting(state, "report-timezone-long"),
  );
  const [modifiedQuestion, setModifiedQuestion] = useState<Question | null>(
    null,
  );

  useEffect(() => {
    if (isOpen && card) {
      dispatch(host.actions.loadMetadataForDocumentCard(card));
    }
  }, [isOpen, card, dispatch, host.actions]);

  const question = useMemo(() => {
    if (!card || !isOpen) {
      return null;
    }

    const baseQuestion = buildQuestion(card);
    if (!modifiedQuestion) {
      setModifiedQuestion(baseQuestion);
    }
    return baseQuestion;
  }, [card, buildQuestion, isOpen, modifiedQuestion]);

  // The modified question is saved as a new card, so the rule applies to it as to a new question
  const requiredFilter = useMemo(
    () =>
      modifiedQuestion
        ? getRequiredFilterState(modifiedQuestion, null)
        : undefined,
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
      // Rebuilt from the store after the fetch, so it carries the metadata
      // that was just loaded.
      setModifiedQuestion(
        selectQuestionFromCard(store.getState(), newQuestion.card()),
      );
    } else {
      setModifiedQuestion(newQuestion);
    }
  };

  const handleSave = async () => {
    if (!modifiedQuestion) {
      return;
    }

    try {
      const modifiedData = {
        dataset_query: modifiedQuestion.datasetQuery(),
        display: modifiedQuestion.display(),
        visualization_settings:
          modifiedQuestion.card().visualization_settings ?? {},
      };

      const newCardId = host.actions.generateDraftCardId();

      dispatch(
        host.actions.createDraftCard({
          originalCard: card,
          modifiedData,
          draftId: newCardId,
        }),
      );

      onSave({ card_id: newCardId });
      onClose();
    } catch (error) {
      console.error("Failed to save modified question:", error);
    }
  };

  return (
    <Modal
      density="relaxed"
      opened={isOpen}
      onClose={onClose}
      size="80%"
      title={t`Modify question`}
    >
      {question && modifiedQuestion ? (
        <>
          <Box h="70vh" className={S.notebookContainer}>
            <Notebook
              question={modifiedQuestion}
              isDirty={true}
              isRunnable={true}
              isResultDirty={true}
              reportTimezone={reportTimezone}
              hasVisualizeButton={false}
              updateQuestion={handleUpdateQuestion}
              requiredFilter={requiredFilter}
            />
          </Box>
          <Modal.Footer>
            <Button variant="subtle" color="neutral" onClick={onClose}>
              {t`Cancel`}
            </Button>
            <Button
              variant="filled"
              disabled={requiredFilter?.violation != null}
              onClick={handleSave}
            >
              {t`Save and use`}
            </Button>
          </Modal.Footer>
        </>
      ) : (
        <Flex h="70vh" align="center" justify="center">
          <Text>{t`Failed to load question data`}</Text>
        </Flex>
      )}
    </Modal>
  );
};
