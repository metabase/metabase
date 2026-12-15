import { closeCompletion } from "@codemirror/autocomplete";
import cx from "classnames";
import {
  type KeyboardEvent,
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";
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
import { isNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";

import { findExpression } from "../../../../components/FormulaEditor";
import { getTooltipPosition } from "../../../../components/expressions/Editor";
import { useFunctionHover } from "../../../../components/expressions/Editor/FunctionHover";
import { SuggestionPopover } from "../../../../components/expressions/Editor/SuggestionPopover";
import { useCustomTooltip } from "../../../../components/expressions/Editor/custom-tooltip";
import { useExtensions } from "../../../../components/expressions/Editor/extensions";
import { AiPrompt } from "../../../../components/expressions/FormulaDraftEditor/AiPrompt";
import { DraftActionButton } from "../../../../components/expressions/FormulaDraftEditor/DraftActionButton";
import { EditorFrame } from "../../../../components/expressions/FormulaDraftEditor/EditorFrame";
import { ErrorBar } from "../../../../components/expressions/FormulaDraftEditor/ErrorBar";
import { ExpressionListButton } from "../../../../components/expressions/FormulaDraftEditor/ExpressionListButton";
import S from "../../../../components/expressions/FormulaDraftEditor/FormulaDraftEditor.module.css";
import { ModeSwitch } from "../../../../components/expressions/FormulaDraftEditor/ModeSwitch";
import { StopGenerationButton } from "../../../../components/expressions/FormulaDraftEditor/StopGenerationButton";
import {
  type ErrorRange,
  setErrorRange,
  useInlineEditorExtensions,
} from "../../../../components/expressions/FormulaDraftEditor/extensions";
import { useAskAi } from "../../../../components/expressions/FormulaDraftEditor/use-ask-ai";
import { useExpressionList } from "../../../../components/expressions/FormulaDraftEditor/use-expression-list";
import { useGenerationFocus } from "../../../../components/expressions/FormulaDraftEditor/use-generation-focus";
import type { NotebookStepDraftPreview } from "../../../types";
import {
  type NotebookEditorTarget,
  useNotebookEditor,
} from "../../NotebookEditorProvider";

import { useExpressionDraft } from "./use-expression-draft";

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

  const rowRef = useRef<HTMLDivElement>(null);

  /**
   * Does nothing when the user has moved the focus out of the editor, for example to rename
   * the column while AI answers.
   */
  const focusCodeEnd = useCallback(() => {
    const focused = document.activeElement;
    const isFocusFree =
      focused === document.body || rowRef.current?.contains(focused) === true;
    if (!isFocusFree) {
      return;
    }
    // the code shows on the next render
    requestAnimationFrame(() => {
      const view = editorRef.current?.view;
      view?.focus();
      view?.dispatch({ selection: { anchor: view.state.doc.length } });
    });
  }, []);

  const ai = useAskAi({
    query,
    stageIndex,
    target,
    availableColumns,
    source: draft.source,
    onSourceChange: draft.onSourceChange,
    onGenerated: draft.runGenerated,
    onEnterCode: focusCodeEnd,
    onClearCode: draft.clear,
  });
  const isAiMode = ai.mode === "ai";
  // only the first mode picks the focus; later switches to code go through focusCodeEnd
  const [isCodeAutoFocused] = useState(!isAiMode);
  const promptRef = useRef<HTMLTextAreaElement>(null);
  const stopButtonRef = useRef<HTMLButtonElement>(null);
  const insertInCode = expressionList.insert;
  const { isGenerating, stop: stopGeneration } = ai;

  useGenerationFocus({ isGenerating, isAiMode, stopButtonRef, promptRef });

  // the list of expressions stays open in Ask AI mode, where its snippets go into the
  // hidden code while the user keeps typing the prompt
  const insertSnippet = useCallback(
    (code: string) => {
      // the answer would replace the code, so the snippet that the user adds wins over it
      if (isGenerating) {
        stopGeneration();
      }
      insertInCode(code);
      if (isAiMode) {
        promptRef.current?.focus();
      }
    },
    [isGenerating, stopGeneration, insertInCode, isAiMode],
  );

  const closeList = expressionList.close;
  const closeExpressionList = useCallback(() => {
    closeList();
    if (isAiMode) {
      promptRef.current?.focus();
    }
  }, [closeList, isAiMode]);

  useEffect(() => {
    const view = editorRef.current?.view;
    if (isAiMode && view !== undefined) {
      closeCompletion(view);
    }
  }, [isAiMode]);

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
    extensions: [
      customTooltip,
      functionHover,
      inlineExtensions,
      ai.codeExtensions,
    ],
  });

  const handleKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    const isModEnter =
      event.key === "Enter" && (event.metaKey || event.ctrlKey);
    if (isModEnter) {
      event.preventDefault();
      event.stopPropagation();
      // the prompt submits itself in Ask AI mode
      if (!isAiMode) {
        draft.submit();
      }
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

  const isPromptToRun = isAiMode && ai.hasPromptToRun;
  const action = isPromptToRun ? "run" : draft.action;
  const handleRun = () => {
    if (isPromptToRun) {
      ai.submit();
    } else {
      if (isAiMode) {
        ai.enterCode();
      }
      draft.run();
    }
  };
  const handleSubmitShortcut = () => {
    if (action === "run") {
      handleRun();
    } else if (action === "done") {
      draft.apply();
    }
  };
  const errorMessage = isAiMode ? ai.error : draft.error?.message;
  const hasExpressionListButton = hasExpressionList && !isAiMode;

  return (
    <EditorFrame data-testid="expression-editor" onKeyDown={handleKeyDown}>
      <Flex
        ref={rowRef}
        align="flex-start"
        gap="md"
        pl={ai.isAvailable ? 0 : "xl"}
        pr="xl"
      >
        {ai.isAvailable && (
          <Flex className={S.modeSwitch}>
            <ModeSwitch
              mode={ai.mode}
              disabled={ai.isGenerating}
              onChange={(mode) =>
                mode === "ai" ? ai.enterAi() : ai.enterCode()
              }
            />
          </Flex>
        )}
        {isAiMode && (
          <AiPrompt
            inputRef={promptRef}
            prompt={ai.prompt}
            attachment={ai.attachment}
            isGenerating={ai.isGenerating}
            onPromptChange={ai.changePrompt}
            onSubmit={handleSubmitShortcut}
            onEnterCode={ai.enterCode}
            onRemoveAttachment={ai.removeAttachment}
          />
        )}
        {/* hidden, not unmounted, in Ask AI mode, so the code keeps its history */}
        <Box
          className={cx(S.code, { [S.hidden]: isAiMode })}
          flex={1}
          miw={0}
          maw="50rem"
        >
          {!draft.isLoading && (
            <CodeMirror
              ref={editorRef}
              data-testid="custom-expression-query-editor"
              className={S.editor}
              basicSetup={BASIC_SETUP}
              extensions={extensions}
              value={draft.source}
              onChange={ai.changeCode}
              indentWithTab={false}
              autoCorrect="off"
              autoFocus={isCodeAutoFocused}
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
          {hasExpressionListButton && (
            <ExpressionListButton
              isOpen={expressionList.panelState !== null}
              onToggle={expressionList.toggle}
            />
          )}
          {ai.isGenerating ? (
            <StopGenerationButton ref={stopButtonRef} onStop={ai.stop} />
          ) : (
            <DraftActionButton
              action={action}
              isApplying={draft.isApplying}
              onCancel={closeEditor}
              onRun={handleRun}
              onDone={draft.apply}
            />
          )}
        </Flex>
      </Flex>
      {isNotNull(errorMessage) && <ErrorBar message={errorMessage} />}
      {!isAiMode && portal}
      {!isAiMode && functionHoverPortal}
      {sidePanelContainer !== null &&
        database !== undefined &&
        expressionList.panelState !== null &&
        createPortal(
          <ExpressionListPanel
            key={expressionList.panelState.key}
            database={database}
            reportTimezone={reportTimezone}
            initialFunctionName={expressionList.panelState.initialFunctionName}
            onSnippetInsert={insertSnippet}
            onClose={closeExpressionList}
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
