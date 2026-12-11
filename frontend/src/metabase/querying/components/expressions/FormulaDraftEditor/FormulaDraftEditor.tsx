import { type KeyboardEvent, useEffect, useRef } from "react";
import { createPortal } from "react-dom";
import { t } from "ttag";

import {
  CodeMirror,
  type CodeMirrorRef,
} from "metabase/common/components/CodeMirror";
import type { ExpressionError } from "metabase/querying/expressions";
import { Box, Flex } from "metabase/ui";
import type * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

import { getTooltipPosition } from "../Editor";
import { useFunctionHover } from "../Editor/FunctionHover";
import { SuggestionPopover } from "../Editor/SuggestionPopover";
import { useCustomTooltip } from "../Editor/custom-tooltip";
import { useExtensions } from "../Editor/extensions";
import { useInitialClause } from "../Editor/utils";
import { ExpressionListPanel } from "../ExpressionListPanel";

import { DraftActionButton } from "./DraftActionButton";
import { EditorFrame, type EditorFrameVariant } from "./EditorFrame";
import { ErrorBar } from "./ErrorBar";
import { ExpressionListButton } from "./ExpressionListButton";
import S from "./FormulaDraftEditor.module.css";
import {
  type ErrorRange,
  setErrorRange,
  useInlineEditorExtensions,
} from "./extensions";
import { useExpressionList } from "./use-expression-list";
import type { FormulaDraftState } from "./use-formula-draft";

const BASIC_SETUP = {
  lineNumbers: false,
  foldGutter: false,
  highlightActiveLine: false,
  highlightActiveLineGutter: false,
};

export type FormulaDraftEditorProps = {
  draft: FormulaDraftState;
  query: Lib.Query;
  stageIndex: number;
  expressionMode: Lib.ExpressionMode;
  availableColumns: Lib.ColumnMetadata[];
  availableMetrics?: Lib.MetricMetadata[];
  database: Database | undefined;
  reportTimezone?: string;
  /** A function that a new draft starts with, as a template to fill in. */
  initialClauseName?: Lib.DefinedClauseName;
  variant?: EditorFrameVariant;
  /** Where the list of expressions opens. Without it, the editor has no list. */
  expressionListContainer?: HTMLElement | null;
  onCancel: () => void;
  /** Escape that CodeMirror didn't use to close a completion list or a snippet. */
  onEscape?: () => void;
};

export function FormulaDraftEditor({
  draft,
  query,
  stageIndex,
  expressionMode,
  availableColumns,
  availableMetrics,
  database,
  reportTimezone,
  initialClauseName,
  variant = "inline",
  expressionListContainer = null,
  onCancel,
  onEscape,
}: FormulaDraftEditorProps) {
  const editorRef = useRef<CodeMirrorRef>(null);
  const expressionList = useExpressionList(editorRef);
  const hasExpressionList =
    expressionListContainer !== null && database !== undefined;
  const insertInitialClause = useInitialClause({
    initialExpressionClause: initialClauseName,
  });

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
    expressionMode,
  });
  const inlineExtensions = useInlineEditorExtensions({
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
    if (isUnhandledEscape && onEscape != null) {
      event.preventDefault();
      event.stopPropagation();
      onEscape();
    }
  };

  return (
    <EditorFrame
      variant={variant}
      data-testid="expression-editor"
      onKeyDown={handleKeyDown}
    >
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
          {hasExpressionList && (
            <ExpressionListButton
              isOpen={expressionList.panelState !== null}
              onToggle={expressionList.toggle}
            />
          )}
          <DraftActionButton
            action={draft.action}
            isApplying={draft.isApplying}
            onCancel={onCancel}
            onRun={draft.run}
            onDone={draft.apply}
          />
        </Flex>
      </Flex>
      {draft.error != null && <ErrorBar message={draft.error.message} />}
      {portal}
      {functionHoverPortal}
      {expressionListContainer !== null &&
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
