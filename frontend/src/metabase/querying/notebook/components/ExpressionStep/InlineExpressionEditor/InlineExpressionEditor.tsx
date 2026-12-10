import { type KeyboardEvent, useEffect, useMemo, useRef } from "react";
import { createPortal } from "react-dom";
import { t } from "ttag";

import { skipToken, useGetDatabaseQuery } from "metabase/api";
import {
  CodeMirror,
  type CodeMirrorRef,
} from "metabase/common/components/CodeMirror";
import { ExpressionListPanel } from "metabase/querying/components/expressions/ExpressionListPanel";
import type { ExpressionError } from "metabase/querying/expressions";
import { Box, Flex } from "metabase/ui";
import * as Lib from "metabase-lib";

import { findExpression } from "../../../../components/FormulaEditor";
import { getTooltipPosition } from "../../../../components/expressions/Editor";
import { useFunctionHover } from "../../../../components/expressions/Editor/FunctionHover";
import { SuggestionPopover } from "../../../../components/expressions/Editor/SuggestionPopover";
import { useCustomTooltip } from "../../../../components/expressions/Editor/custom-tooltip";
import { useExtensions } from "../../../../components/expressions/Editor/extensions";
import type { NotebookStepDraftPreview } from "../../../types";
import {
  type NotebookEditorTarget,
  useNotebookEditor,
} from "../../NotebookEditorProvider";

import { DraftActionButton } from "./DraftActionButton";
import { EditorFrame } from "./EditorFrame";
import { ErrorBar } from "./ErrorBar";
import { ExpressionListButton } from "./ExpressionListButton";
import S from "./InlineExpressionEditor.module.css";
import {
  type ErrorRange,
  setErrorRange,
  useInlineEditorExtensions,
} from "./extensions";
import { useExpressionDraft } from "./use-expression-draft";
import { useExpressionList } from "./use-expression-list";

const BASIC_SETUP = {
  lineNumbers: false,
  foldGutter: false,
  highlightActiveLine: false,
  highlightActiveLineGutter: false,
};

export type InlineExpressionEditorProps = {
  query: Lib.Query;
  stageIndex: number;
  target: NotebookEditorTarget;
  /** The name the user gave a new column before it is added. */
  customName?: string;
  reportTimezone: string;
  draftPreview: NotebookStepDraftPreview | undefined;
  updateQuery: (query: Lib.Query) => Promise<void>;
  onDraftNameChange: (name: string | undefined) => void;
};

export function InlineExpressionEditor({
  query,
  stageIndex,
  target,
  customName,
  reportTimezone,
  draftPreview,
  updateQuery,
  onDraftNameChange,
}: InlineExpressionEditorProps) {
  const { closeEditor, runAfterDiscard, setIsDirty, sidePanelContainer } =
    useNotebookEditor();
  const editorRef = useRef<CodeMirrorRef>(null);
  const expressionList = useExpressionList(editorRef);
  const databaseId = Lib.databaseID(query);
  const { data: database } = useGetDatabaseQuery(
    databaseId != null ? { id: databaseId } : skipToken,
  );
  const hasExpressionList =
    sidePanelContainer !== null && database !== undefined;

  const expression =
    target.type === "edit"
      ? findExpression(query, stageIndex, target.clause)
      : undefined;
  const expressionIndex = expression?.index;
  const availableColumns = useMemo(
    () => Lib.expressionableColumns(query, stageIndex, expressionIndex),
    [query, stageIndex, expressionIndex],
  );

  const draft = useExpressionDraft({
    query,
    stageIndex,
    target,
    customName,
    expressionIndex,
    availableColumns,
    database,
    draftPreview,
    updateQuery,
    onClose: closeEditor,
  });

  const isTargetRemoved = target.type === "edit" && expression == null;
  useEffect(() => {
    if (isTargetRemoved && !draft.isApplying) {
      closeEditor();
    }
  }, [isTargetRemoved, draft.isApplying, closeEditor]);

  useEffect(() => setIsDirty(draft.isDirty), [draft.isDirty, setIsDirty]);
  useEffect(() => {
    onDraftNameChange(draft.draftName);
    return () => onDraftNameChange(undefined);
  }, [draft.draftName, onDraftNameChange]);
  useEffect(() => {
    editorRef.current?.view?.dispatch({
      effects: setErrorRange.of(getErrorRange(draft.error)),
    });
  }, [draft.error]);

  const [customTooltip, portal] = useCustomTooltip({
    getPosition: getTooltipPosition,
    render: (props) => (
      <SuggestionPopover
        query={query}
        stageIndex={stageIndex}
        database={database}
        reportTimezone={reportTimezone}
        {...props}
      />
    ),
  });
  const [functionHover, functionHoverPortal] = useFunctionHover({
    database,
    reportTimezone,
    expressionMode: "expression",
  });
  const inlineExtensions = useInlineEditorExtensions({
    placeholderText: t`Write an expression`,
  });
  const extensions = useExtensions({
    expressionMode: "expression",
    query,
    stageIndex,
    availableColumns,
    database,
    hasLinter: false,
    hasCodeAssistance: true,
    openExpressionList: hasExpressionList ? expressionList.open : undefined,
    extensions: [customTooltip, functionHover, inlineExtensions],
  });

  const handleKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    const isModEnter =
      event.key === "Enter" && (event.metaKey || event.ctrlKey);
    if (isModEnter) {
      event.preventDefault();
      event.stopPropagation();
      draft.submit();
      return;
    }
    // CodeMirror uses Escape first to close a completion list or a snippet
    const isUnhandledEscape =
      event.key === "Escape" &&
      !event.defaultPrevented &&
      !event.nativeEvent.isComposing;
    if (isUnhandledEscape) {
      event.preventDefault();
      event.stopPropagation();
      runAfterDiscard(closeEditor);
    }
  };

  return (
    <EditorFrame data-testid="expression-editor" onKeyDown={handleKeyDown}>
      <Flex align="flex-start" gap="md" px="xl">
        <Box className={S.code} flex={1} miw={0} maw="50rem">
          {!draft.isLoading && (
            <CodeMirror
              ref={editorRef}
              data-testid="custom-expression-query-editor"
              className={S.editor}
              basicSetup={BASIC_SETUP}
              extensions={extensions}
              value={draft.source}
              onChange={draft.onSourceChange}
              indentWithTab={false}
              autoCorrect="off"
              autoFocus
            />
          )}
        </Box>
        <Flex
          align="center"
          gap="md"
          justify="flex-end"
          flex="none"
          h="1.5rem"
          mt="1.25rem"
          ml="auto"
        >
          {hasExpressionList && (
            <ExpressionListButton
              isOpen={expressionList.panelState !== null}
              onToggle={expressionList.toggle}
            />
          )}
          <DraftActionButton
            action={draft.action}
            isApplying={draft.isApplying}
            onCancel={closeEditor}
            onRun={draft.run}
            onDone={draft.apply}
          />
        </Flex>
      </Flex>
      {draft.error != null && <ErrorBar message={draft.error.message} />}
      {portal}
      {functionHoverPortal}
      {sidePanelContainer !== null &&
        database !== undefined &&
        expressionList.panelState !== null &&
        createPortal(
          <ExpressionListPanel
            key={expressionList.panelState.key}
            database={database}
            reportTimezone={reportTimezone}
            initialFunctionName={expressionList.panelState.initialFunctionName}
            onSnippetInsert={expressionList.insert}
            onClose={expressionList.close}
          />,
          sidePanelContainer,
        )}
    </EditorFrame>
  );
}

function getErrorRange(error: ExpressionError | null): ErrorRange | null {
  if (error?.pos == null) {
    return null;
  }
  return { from: error.pos, to: error.pos + (error.len ?? 0) };
}
