import { closeCompletion } from "@codemirror/autocomplete";
import cx from "classnames";
import {
  type KeyboardEvent,
  type ReactNode,
  type RefObject,
  useCallback,
  useEffect,
  useRef,
  useState,
} from "react";
import { createPortal, flushSync } from "react-dom";
import { useMount } from "react-use";
import { t } from "ttag";

import {
  CodeMirror,
  type CodeMirrorRef,
} from "metabase/common/components/CodeMirror";
import type { ExpressionError } from "metabase/querying/expressions";
import { Box, Flex } from "metabase/ui";
import { isNotNull } from "metabase/utils/types";
import type * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

import { DiffControls } from "../../CodeMirrorEditor/DiffControls";
import { getTooltipPosition } from "../Editor";
import { useFunctionHover } from "../Editor/FunctionHover";
import { SuggestionPopover } from "../Editor/SuggestionPopover";
import { useCustomTooltip } from "../Editor/custom-tooltip";
import { useExtensions } from "../Editor/extensions";
import { useInitialClause } from "../Editor/utils";
import { ExpressionListPanel } from "../ExpressionListPanel";

import { AiPrompt } from "./AiPrompt";
import { DraftActionButton } from "./DraftActionButton";
import { EditorFrame, type EditorFrameVariant } from "./EditorFrame";
import { ErrorBar } from "./ErrorBar";
import { ExpressionListButton } from "./ExpressionListButton";
import { FormatButton } from "./FormatButton";
import S from "./FormulaDraftEditor.module.css";
import { ModeSwitch } from "./ModeSwitch";
import { SqlConversionHint } from "./SqlConversionHint";
import { StopGenerationButton } from "./StopGenerationButton";
import { trackEditorOpened } from "./analytics";
import {
  type ErrorRange,
  setErrorRange,
  useInlineEditorExtensions,
} from "./extensions";
import { type AskAiGeneration, useAskAi } from "./use-ask-ai";
import { useExpressionList } from "./use-expression-list";
import type { FormulaDraftState } from "./use-formula-draft";
import { useGenerationFocus } from "./use-generation-focus";
import { useGetColumnValues } from "./use-get-column-values";
import { useSqlConversion } from "./use-sql-conversion";

const BASIC_SETUP = {
  lineNumbers: false,
  foldGutter: false,
  highlightActiveLine: false,
  highlightActiveLineGutter: false,
};

export type FormulaDraftEditorProps = {
  rowRef: RefObject<HTMLDivElement | null>;
  draft: FormulaDraftState;
  query: Lib.Query;
  stageIndex: number;
  expressionMode: Lib.ExpressionMode;
  availableColumns: Lib.ColumnMetadata[];
  availableMetrics?: Lib.MetricMetadata[];
  database: Database | undefined;
  reportTimezone?: string;
  initialExpressionClause?: Lib.DefinedClauseName;
  askAi?: { generation: AskAiGeneration; isNewClause: boolean };
  variant?: EditorFrameVariant;
  expressionListContainer?: HTMLElement | null;
  onCancel: () => void;
  onUnhandledEscape?: () => void;
  setHasPendingPrompt?: (hasPendingPrompt: boolean) => void;
};

export function FormulaDraftEditor({
  rowRef,
  draft,
  query,
  stageIndex,
  expressionMode,
  availableColumns,
  availableMetrics,
  database,
  reportTimezone,
  initialExpressionClause,
  askAi,
  variant = "inline",
  expressionListContainer = null,
  onCancel,
  onUnhandledEscape,
  setHasPendingPrompt,
}: FormulaDraftEditorProps) {
  const { location, isNewClause } = draft;
  useMount(() => trackEditorOpened(location, isNewClause));

  const editorRef = useRef<CodeMirrorRef>(null);
  const expressionList = useExpressionList(editorRef, location);
  const hasExpressionList =
    expressionListContainer !== null && database !== undefined;
  const insertInitialClause = useInitialClause({ initialExpressionClause });

  const moveFocusToCodeEnd = useCallback(() => {
    // the code shows on the next render
    requestAnimationFrame(() => {
      const view = editorRef.current?.view;
      view?.focus();
      view?.dispatch({
        selection: { anchor: view.state.doc.length },
        scrollIntoView: true,
      });
    });
  }, []);

  /**
   * Does nothing when the user has moved the focus out of the editor, for example to rename
   * the column while AI answers.
   */
  const focusCodeEnd = useCallback(() => {
    const focused = document.activeElement;
    const isFocusFree =
      focused === document.body || rowRef.current?.contains(focused) === true;
    if (isFocusFree) {
      moveFocusToCodeEnd();
    }
  }, [moveFocusToCodeEnd, rowRef]);

  // a picked function is a template to fill in, so only a blank new clause starts with the prompt
  const isBlankNewClause =
    askAi?.isNewClause === true && initialExpressionClause === undefined;
  const ai = useAskAi({
    location,
    generation: askAi?.generation,
    isNewClause: isBlankNewClause,
    source: draft.source,
    onSourceChange: draft.onSourceChange,
    onGenerated: draft.runGenerated,
    onEnterCode: focusCodeEnd,
    onClearCode: draft.clear,
  });
  const isAiMode = ai.mode === "ai";
  const sqlConversion = useSqlConversion({
    draft,
    isEnabled: !isAiMode,
    query,
    stageIndex,
    availableColumns,
    onChoose: moveFocusToCodeEnd,
  });
  const conversionReview = sqlConversion.review;
  const isReviewing = conversionReview !== null;
  // only the first mode picks the focus; later switches to code go through focusCodeEnd
  const [isCodeAutoFocused] = useState(!isAiMode);
  const promptRef = useRef<HTMLTextAreaElement>(null);
  const stopButtonRef = useRef<HTMLButtonElement>(null);
  const insertInCode = expressionList.insert;
  const { isGenerating, hasPendingPrompt, stop: stopGeneration, showCode } = ai;

  useEffect(() => {
    setHasPendingPrompt?.(hasPendingPrompt);
  }, [hasPendingPrompt, setHasPendingPrompt]);

  useGenerationFocus({ isGenerating, isAiMode, stopButtonRef, promptRef });

  const insertSnippet = useCallback(
    (code: string) => {
      // the answer would replace the code, so the snippet that the user adds wins over it
      if (isGenerating) {
        stopGeneration();
      }
      if (isAiMode) {
        flushSync(showCode);
      }
      insertInCode(code);
    },
    [isGenerating, stopGeneration, isAiMode, showCode, insertInCode],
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

  // a rejected review shows the original code again, which needs its error mark back
  useEffect(() => {
    if (!isReviewing) {
      editorRef.current?.view?.dispatch({
        effects: setErrorRange.of(getErrorRange(draft.error)),
      });
    }
  }, [draft.error, isReviewing]);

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
    expressionMode,
  });
  const getColumnValues = useGetColumnValues(query);
  const inlineExtensions = useInlineEditorExtensions({
    accessibleName: t`Expression`,
    placeholderText: t`Write an expression`,
  });
  const extensions = useExtensions({
    expressionMode,
    query,
    stageIndex,
    availableColumns,
    availableMetrics,
    database,
    hasLinter: false,
    hasCodeAssistance: true,
    openExpressionList: hasExpressionList
      ? expressionList.openFromAutocomplete
      : undefined,
    getColumnValues: expressionMode === "filter" ? getColumnValues : undefined,
    extensions: [
      customTooltip,
      functionHover,
      inlineExtensions,
      ai.codeExtensions,
      sqlConversion.reviewExtensions,
      draft.originExtension,
    ],
  });

  const handleKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    const isModEnter =
      event.key === "Enter" && (event.metaKey || event.ctrlKey);
    if (isModEnter) {
      event.preventDefault();
      event.stopPropagation();
      // the prompt submits itself in Ask AI mode
      if (!isAiMode && !isReviewing) {
        draft.submit();
      }
      return;
    }
    // CodeMirror uses Escape first to close a completion list or a snippet
    const isUnhandledEscape =
      event.key === "Escape" &&
      !event.defaultPrevented &&
      !event.nativeEvent.isComposing;
    if (isUnhandledEscape && isReviewing) {
      event.preventDefault();
      event.stopPropagation();
      sqlConversion.reject();
      return;
    }
    if (isUnhandledEscape && onUnhandledEscape !== undefined) {
      event.preventDefault();
      event.stopPropagation();
      onUnhandledEscape();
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
  const handleDone = async () => {
    const error = await draft.apply();
    // a formula error shows only with the code
    if (error !== null && isAiMode) {
      ai.enterCode();
    }
  };
  const handleSubmitShortcut = () => {
    const shortcutAction = isPromptToRun ? "run" : draft.shortcutAction;
    if (shortcutAction === "run") {
      handleRun();
    } else if (shortcutAction === "done") {
      handleDone();
    }
  };
  const errorMessage = isAiMode ? ai.error : draft.error?.message;
  const sqlHint = sqlConversion.hint;
  let errorBarContent: ReactNode = errorMessage;
  if (isReviewing) {
    errorBarContent = conversionReview.acceptError;
  } else if (sqlHint !== null) {
    errorBarContent = (
      <SqlConversionHint
        canConvert={sqlHint.canConvert}
        onConvert={sqlConversion.convert}
      />
    );
  }
  const hasExpressionListButton = hasExpressionList && !isAiMode;
  // the inline editor has none, because its Run also formats
  const hasFormatButton =
    hasExpressionListButton && variant === "popover" && !isReviewing;

  return (
    <EditorFrame
      variant={variant}
      data-testid="expression-editor"
      onKeyDown={handleKeyDown}
    >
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
              onChange={ai.switchMode}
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
            onEnterCode={() => ai.switchMode("code")}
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
              value={conversionReview?.proposed ?? draft.source}
              onChange={
                isReviewing ? sqlConversion.changeProposed : ai.changeCode
              }
              indentWithTab={false}
              tabMovesFocus
              autoCorrect="off"
              autoFocus={isCodeAutoFocused}
              onCreateEditor={insertInitialClause}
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
          {hasFormatButton && (
            <FormatButton
              isDisabled={draft.action === "cancel" || draft.isApplying}
              onFormat={draft.submit}
            />
          )}
          {ai.isGenerating ? (
            <StopGenerationButton ref={stopButtonRef} onStop={ai.stop} />
          ) : (
            <DraftActionButton
              action={action}
              isDisabled={draft.isApplying || isReviewing}
              onCancel={onCancel}
              onRun={handleRun}
              onDone={handleDone}
            />
          )}
        </Flex>
      </Flex>
      {isReviewing && (
        <DiffControls
          portalTarget={sqlConversion.diffControls.portalTarget}
          shortcuts={sqlConversion.diffControls.shortcuts}
          onAcceptProposed={sqlConversion.accept}
          onRejectProposed={sqlConversion.reject}
        />
      )}
      {isNotNull(errorBarContent) && <ErrorBar>{errorBarContent}</ErrorBar>}
      {!isAiMode && portal}
      {!isAiMode && functionHoverPortal}
      {expressionListContainer !== null &&
        database !== undefined &&
        expressionList.panelState !== null &&
        createPortal(
          <ExpressionListPanel
            key={expressionList.panelState.key}
            expressionMode={expressionMode}
            database={database}
            reportTimezone={reportTimezone}
            initialFunctionName={expressionList.panelState.initialFunctionName}
            onSnippetInsert={insertSnippet}
            onClose={closeExpressionList}
          />,
          expressionListContainer,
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
