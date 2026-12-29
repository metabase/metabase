import { useMemo, useState } from "react";
import { createPortal } from "react-dom";
import { t } from "ttag";

import { useLocale } from "metabase/common/hooks";
import { useTranslateContent } from "metabase/content-translation/hooks";
import { PLUGIN_CONTENT_TRANSLATION } from "metabase/content-translation/plugins";
import * as Lib from "metabase-lib";

import { trackExpressionRenamed } from "../../../components/expressions/FormulaDraftEditor/analytics";
import type { NotebookStepProps } from "../../types";
import { ClauseStep, InlineClauseItem, type PillRename } from "../ClauseStep";
import {
  useFormulaUpdate,
  useNotebookEditor,
  useStepEditor,
} from "../NotebookEditorProvider";

import { AggregationPopover } from "./AggregationPopover";
import { CustomAggregationEditor } from "./CustomAggregationEditor";
import { isInlineAggregation } from "./utils";

type DraftName = {
  session: number;
  name: string;
};

type AggregateStepProps = NotebookStepProps & {
  editorSlot?: HTMLElement | null;
};

export function AggregateStep({
  query,
  step,
  color,
  isLastOpened,
  readOnly,
  reportTimezone,
  draftPreview,
  updateQuery,
  editorSlot,
}: AggregateStepProps) {
  const { question, stageIndex } = step;
  const { updateFormula, removeAfterRename } = useFormulaUpdate(
    query,
    stageIndex,
    "aggregation",
    updateQuery,
  );
  const isMetric = question.type() === "metric";
  const tc = useTranslateContent();
  const { locale } = useLocale();
  const { isDiscardPending } = useNotebookEditor();
  const stepEditor = useStepEditor(step.id, draftPreview);
  const { editor } = stepEditor;
  const [draftName, setDraftName] = useState<DraftName | null>(null);
  const editorDraftName =
    editor !== null && draftName?.session === editor.session
      ? draftName.name
      : undefined;

  const aggregations = useMemo(() => {
    return Lib.aggregations(query, stageIndex);
  }, [query, stageIndex]);

  const hasAddButton =
    !readOnly &&
    !stepEditor.isDraftOpen &&
    (!isMetric || aggregations.length === 0);
  const hasRemoveButton = !readOnly && !isMetric;

  const handleReorderAggregation = (
    sourceClause: Lib.AggregationClause,
    targetClause: Lib.AggregationClause,
  ) => {
    const nextQuery = Lib.swapClauses(
      query,
      stageIndex,
      sourceClause,
      targetClause,
    );
    updateQuery(nextQuery);
  };

  const handleRemoveAggregation = (
    clause: Lib.AggregationClause,
    index: number,
  ) =>
    stepEditor.removeClause(clause, () =>
      removeAfterRename((currentQuery) => {
        const currentClause = Lib.aggregations(currentQuery, stageIndex)[index];
        return updateQuery(
          Lib.removeClause(currentQuery, stageIndex, currentClause),
        );
      }),
    );

  const getRename = (
    aggregation: Lib.AggregationClause,
    index: number,
  ): PillRename => ({
    name: Lib.displayInfo(query, stageIndex, aggregation).displayName,
    onStart: stepEditor.startRename,
    onRename: async (name) => {
      const isRenamed = await updateFormula(
        Lib.replaceClause(
          query,
          stageIndex,
          aggregation,
          Lib.withExpressionName(aggregation, name),
        ),
        index,
      );
      if (isRenamed) {
        trackExpressionRenamed("notebook_summary", "existing");
      }
    },
  });

  const getInlineItem = (aggregation: Lib.AggregationClause, index: number) =>
    isInlineAggregation(query, stageIndex, aggregation)
      ? {
          clause: aggregation,
          name: renderAggregationName(aggregation),
          isActive: stepEditor.isEdited(aggregation),
          onOpen: () => stepEditor.toggleClause(aggregation),
          rename: getRename(aggregation, index),
        }
      : undefined;

  const getDraftRename = (session: number): PillRename => ({
    name: editorDraftName ?? t`New summary`,
    onStart: () => true,
    onRename: (name) => {
      trackExpressionRenamed("notebook_summary", "new");
      setDraftName({ session, name });
    },
  });

  const renderAggregationName = (aggregation: Lib.AggregationClause) =>
    PLUGIN_CONTENT_TRANSLATION.translateColumnDisplayName({
      displayName: Lib.displayInfo(query, stageIndex, aggregation)
        .longDisplayName,
      tc,
      locale,
    });

  const inlineEditor = editor !== null && (
    <CustomAggregationEditor
      key={editor.session}
      query={query}
      stageIndex={stageIndex}
      target={editor.target}
      draftName={editorDraftName}
      reportTimezone={reportTimezone}
      draftPreview={draftPreview}
      updateQuery={(nextQuery) =>
        updateFormula(nextQuery, aggregations.findIndex(stepEditor.isEdited))
      }
    />
  );

  return (
    <>
      <ClauseStep
        items={aggregations}
        initialAddText={t`Pick a function or metric`}
        readOnly={readOnly}
        color={color}
        isLastOpened={isLastOpened}
        hasAddButton={hasAddButton}
        hasRemoveButton={hasRemoveButton}
        renderName={renderAggregationName}
        renderPopover={({ item: aggregation, index, onClose }) => (
          <AggregationPopover
            query={query}
            stageIndex={stageIndex}
            clause={aggregation}
            clauseIndex={index}
            onQueryChange={(nextQuery) => updateFormula(nextQuery, index)}
            onClose={onClose}
            onOpenExpressionEditor={(clauseName) => {
              onClose();
              if (aggregation !== undefined) {
                stepEditor.openClause(aggregation);
              } else {
                stepEditor.openDraft(clauseName);
              }
            }}
            readOnly={readOnly}
          />
        )}
        getInlineItem={getInlineItem}
        isItemEdited={stepEditor.isEdited}
        extraItems={
          editor !== null &&
          stepEditor.isDraftOpen && (
            <InlineClauseItem
              color={color}
              name={editorDraftName ?? t`New summary`}
              readOnly={false}
              isActive
              hasRemoveButton
              isPlaceholder={editorDraftName === undefined}
              rename={getDraftRename(editor.session)}
              onOpen={isDiscardPending ? undefined : stepEditor.closeDraft}
              onRemove={stepEditor.closeDraft}
            />
          )
        }
        onReorder={handleReorderAggregation}
        onRemove={handleRemoveAggregation}
        data-testid="aggregate-step"
      />
      {editorSlot && inlineEditor
        ? createPortal(inlineEditor, editorSlot)
        : inlineEditor}
    </>
  );
}
