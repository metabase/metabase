import { useMemo, useState } from "react";
import { t } from "ttag";
import _ from "underscore";

import {
  selectQuestionFromCard,
  selectQuestionFromOptsBuilder,
} from "metabase/metadata-store";
import { Notebook } from "metabase/querying/notebook/components/Notebook";
import { getRequiredFilterState } from "metabase/querying/required-filter";
import { useDispatch, useSelector, useStore } from "metabase/redux";
import { useEditorHost } from "metabase/rich_text_editing/tiptap/EditorHost";
import { getSetting } from "metabase/settings";
import { Box, Button, Modal } from "metabase/ui";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import S from "./CreateStructuredQuestionModal.module.css";

interface CreateQuestionModalProps {
  onSave: (id: number, name: string) => void;
  onClose: () => void;
}

export const CreateStructuredQuestionModal = ({
  onSave,
  onClose,
}: CreateQuestionModalProps) => {
  const store = useStore();
  const dispatch = useDispatch();
  const host = useEditorHost();

  const [modifiedQuestion, setModifiedQuestion] = useState<Question>(() =>
    selectQuestionFromOptsBuilder(store.getState())({}),
  );

  const reportTimezone = useSelector((state) =>
    getSetting(state, "report-timezone-long"),
  );

  const requiredFilter = useMemo(
    () => getRequiredFilterState(modifiedQuestion, null),
    [modifiedQuestion],
  );

  const canSave = useMemo(
    () =>
      Lib.canSave(modifiedQuestion.query(), modifiedQuestion.type()) &&
      !requiredFilter.violation,
    [modifiedQuestion, requiredFilter],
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
      onClose();
    } catch (error) {
      console.error("Failed to save modified question:", error);
    }
  };

  return (
    <Modal
      density="relaxed"
      opened
      onClose={onClose}
      size="80%"
      title={t`Create new question`}
      classNames={{ content: S.modalContent, body: S.modalBody }}
    >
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
          disabled={!canSave}
          onClick={handleSaveStructuredQuestion}
        >
          {t`Save and use`}
        </Button>
      </Modal.Footer>
    </Modal>
  );
};
