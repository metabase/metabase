import { useCallback, useEffect, useMemo, useRef } from "react";
import { createPortal } from "react-dom";

import { skipToken, useGetDatabaseQuery } from "metabase/api";
import { hasFeature } from "metabase/databases";
import { useIsCurrentQuery } from "metabase/querying/common/hooks/use-is-current-query";
import {
  type NamedExpression,
  isDefaultFormulaName,
  trackFormulaBarOpened,
  trackFormulaBarSubmitted,
} from "metabase/querying/components/FormulaEditor";
import { format } from "metabase/querying/expressions";
import * as Lib from "metabase-lib";

import { FormulaBarFrame, useFormulaBarSlot } from "../../../FormulaBar";
import type { DraftFormulaChipHandle } from "../SummaryWells/DraftFormulaChip";
import { getFormulaBarLocation } from "../analytics";
import type { SummaryWellId } from "../types";

import { SummaryFormulaEditor } from "./SummaryFormulaEditor";
import type {
  SummaryFormulaBarOptions,
  SummaryFormulaClause,
  SummaryFormulaEditTrigger,
  SummaryFormulaInput,
} from "./types";
import { useEditorSource } from "./use-editor-source";
import { useSummaryFormulaDraft } from "./use-summary-formula-draft";
import {
  addSummaryFormula,
  editSummaryFormula,
  findSummaryFormula,
} from "./utils";

export function useSummaryFormulaBar({
  query,
  stageIndex,
  isPivotMode,
  onAdd,
  onEdit,
}: SummaryFormulaBarOptions) {
  const slot = useFormulaBarSlot();
  const isCurrentQuery = useIsCurrentQuery(query, stageIndex);
  const draftChipRef = useRef<DraftFormulaChipHandle>(null);
  const editorSource = useEditorSource();
  const { draft, isActive, open, close, isCurrent, updateEditOriginal } =
    useSummaryFormulaDraft(editorSource.detach);
  const databaseId = Lib.databaseID(query);
  const { data: database } = useGetDatabaseQuery(
    slot && databaseId != null ? { id: databaseId } : skipToken,
  );
  const editedFormula = useMemo(
    () =>
      draft?.kind === "edit"
        ? findSummaryFormula(query, stageIndex, draft.wellId, draft.clause)
        : null,
    [query, stageIndex, draft],
  );
  // The edited chip can go away under the bar, from its remove button or Clear all.
  const isEditedFormulaGone =
    isActive && draft?.kind === "edit" && !editedFormula;
  const isRowsWellGone = isActive && draft?.wellId === "rows" && !isPivotMode;
  const isDraftTargetGone = isEditedFormulaGone || isRowsWellGone;
  const openDraft = isActive && !isDraftTargetGone ? draft : null;
  const openFormula = openDraft?.kind === "edit" ? editedFormula : null;

  useEffect(() => {
    if (isDraftTargetGone) {
      close();
    }
  }, [isDraftTargetGone, close]);

  const handleDraftNameChange = useCallback(
    (name: string, source: string) =>
      draftChipRef.current?.setFormula(name, source),
    [],
  );

  const handleSubmit = (expression: NamedExpression) => {
    if (!isCurrentQuery()) {
      return;
    }
    if (openDraft?.kind === "new") {
      onAdd(
        addSummaryFormula(query, stageIndex, openDraft.wellId, expression),
        openDraft.wellId,
      );
      trackFormulaBarSubmitted(
        getFormulaBarLocation(openDraft.wellId),
        "new",
        "success",
      );
    } else if (
      openDraft?.kind === "edit" &&
      openDraft.original.status === "ready" &&
      openFormula
    ) {
      const { original, wellId } = openDraft;
      const location = getFormulaBarLocation(wellId);
      // Replacing an unchanged formula still rewrites the clauses that refer to it, so skip it.
      if (expression.source === original.source) {
        trackFormulaBarSubmitted(location, "edit", "success");
      } else {
        editSummaryFormula(
          query,
          stageIndex,
          openFormula,
          expression,
          original.hasCustomName,
        ).then((result) => {
          if (isCurrentQuery()) {
            onEdit(result.query, result.options);
            trackFormulaBarSubmitted(location, "edit", "success");
          }
        });
      }
    }
    close();
  };

  const editFormula = (
    wellId: SummaryWellId,
    clause: SummaryFormulaClause,
    input: HTMLInputElement | null,
    trigger: SummaryFormulaEditTrigger,
  ) => {
    if (openFormula && Lib.isSameClause(openFormula.clause, clause)) {
      editorSource.focus();
      return;
    }
    const formula = findSummaryFormula(query, stageIndex, wellId, clause);
    if (!formula) {
      return;
    }
    const key = open(input, {
      kind: "edit",
      wellId,
      clause,
      source: "",
      original: { status: "loading" },
    });
    trackFormulaBarOpened(getFormulaBarLocation(wellId), trigger);
    // the bar holds one line, so the printer must not wrap
    format(formula.clause, { query, stageIndex, printWidth: Infinity }).then(
      (source) => {
        // a formula opened since, new or edited, has taken the bar
        if (isCurrent(key)) {
          const { name } = formula;
          updateEditOriginal(key, {
            status: "ready",
            source,
            hasCustomName: name != null && !isDefaultFormulaName(name, source),
          });
          editorSource.showEditedSource(source);
        }
      },
      () => updateEditOriginal(key, { status: "failed" }),
    );
  };

  const closeUnchanged = (clause: SummaryFormulaClause) => {
    if (
      openDraft?.kind !== "edit" ||
      !openFormula ||
      !Lib.isSameClause(openFormula.clause, clause)
    ) {
      return true;
    }
    const { original } = openDraft;
    const originalSource = original.status === "ready" ? original.source : "";
    const source = editorSource.getSource() ?? originalSource;
    if (source !== originalSource) {
      return false;
    }
    close();
    return true;
  };

  const getFormulaInput = (
    wellId: SummaryWellId,
  ): SummaryFormulaInput | undefined => {
    const feature =
      wellId === "values" ? "expression-aggregations" : "expressions";
    if (!slot || !database || !hasFeature(database, feature)) {
      return undefined;
    }
    return {
      start: (source, input, trigger, onReady, name) => {
        open(input, { kind: "new", wellId, source, name });
        trackFormulaBarOpened(getFormulaBarLocation(wellId), trigger);
        editorSource.startNew(wellId, source, onReady);
      },
      isPending: () => editorSource.isNewPending(wellId),
      update: (source) => editorSource.updateNew(wellId, source),
      edit: (clause, input, trigger) =>
        editFormula(wellId, clause, input, trigger),
      closeUnchanged,
    };
  };

  const bar =
    slot &&
    createPortal(
      <FormulaBarFrame>
        {openDraft ? (
          <SummaryFormulaEditor
            query={query}
            stageIndex={stageIndex}
            database={database}
            draft={openDraft}
            formula={openFormula}
            onEditorCreate={editorSource.handleEditorCreate}
            onNameChange={handleDraftNameChange}
            onSubmit={handleSubmit}
            onCancel={close}
          />
        ) : null}
      </FormulaBarFrame>,
      slot,
    );

  return {
    bar,
    draftFormula:
      openDraft?.kind === "new"
        ? {
            wellId: openDraft.wellId,
            draftKey: openDraft.key,
            handleRef: draftChipRef,
            onFocus: editorSource.focus,
            onCancel: close,
          }
        : null,
    editingFormulaClause: openFormula?.clause,
    formulaInputs: {
      values: getFormulaInput("values"),
      columns: getFormulaInput("columns"),
      rows: getFormulaInput("rows"),
    },
  };
}
