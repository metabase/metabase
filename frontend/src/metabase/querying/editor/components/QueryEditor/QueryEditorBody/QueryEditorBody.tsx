import cx from "classnames";
import { type ReactNode, useMemo, useState } from "react";
import { ResizableBox } from "react-resizable";
import { useWindowSize } from "react-use";

import type { OmniPickerItem } from "metabase/common/components/Pickers";
import { ResizeHandle } from "metabase/common/components/ResizeHandle";
import { NativeQueryEditor } from "metabase/querying/components/NativeQueryEditor";
import { Notebook } from "metabase/querying/notebook/components/Notebook";
import type { RequiredFilterState } from "metabase/querying/required-filter";
import type { QueryModalType } from "metabase/redux/store";
import { useSetting } from "metabase/settings";
import { Box } from "metabase/ui";
import type * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type {
  BaseRecentCollectionItem,
  CardId,
  NativeQuerySnippet,
} from "metabase-types/api";

import type {
  QueryEditorDatabasePickerItem,
  SelectionRange,
} from "../../../types";

import S from "./QueryEditorBody.module.css";
import { RefreshButton } from "./RefreshButton";

const DEFAULT_EDITOR_HEIGHT = 550;
const NATIVE_HEADER_HEIGHT = 55;
const HEADER_HEIGHT = 65 + 50;
const PREVIEW_MAX_INITIAL_HEIGHT = 192;

const NATIVE_EDITOR_SIDEBAR_FEATURES = {
  dataReference: true,
  snippets: true,
  formatQuery: true,
  variables: true,
};

type QueryEditorBodyProps = {
  extraButton?: ReactNode;
  parametersList: ReactNode;
  question: Question;
  modalSnippet?:
    | NativeQuerySnippet
    | Partial<Omit<NativeQuerySnippet, "id">>
    | null;
  nativeEditorSelectedText?: string | null;
  readOnly?: boolean;
  resizable?: boolean;
  canChangeDatabase?: boolean;
  isNative: boolean;
  isRunnable: boolean;
  isRunning: boolean;
  isResultDirty: boolean;
  isShowingDataReference: boolean;
  isShowingSnippetSidebar: boolean;
  isShowingTemplateTagsSidebar: boolean;
  shouldDisableDatabase?: (database: QueryEditorDatabasePickerItem) => boolean;
  shouldDisableItem?: (
    item: OmniPickerItem | BaseRecentCollectionItem,
  ) => boolean;
  getItemTooltip?: (
    item: OmniPickerItem | BaseRecentCollectionItem,
  ) => string | undefined;
  shouldShowLibrary?: boolean;
  onBlur?: () => void;
  onChange: (newQuestion: Question) => void;
  onRunQuery: () => Promise<void>;
  onToggleDataReference: () => void;
  onToggleSnippetSidebar: () => void;
  onToggleTemplateTagsSidebar: () => void;
  onCancelQuery: () => void;
  onInsertSnippet: (snippet: NativeQuerySnippet) => void;
  onChangeModalSnippet: (snippet: NativeQuerySnippet | null) => void;
  onChangeNativeEditorSelection: (range: SelectionRange[]) => void;
  onOpenModal: (type: QueryModalType) => void;
  editorHeight?: number;
  hideRunButton?: boolean;
  hidePreview?: boolean;
  hidePreviewQueryButton?: boolean;
  topBarInnerContent?: ReactNode;
  availableHeight?: number;
  requiredFilter?: RequiredFilterState;
  editedQuestionId?: CardId;
};

export function QueryEditorBody({
  extraButton,
  parametersList,
  question,
  modalSnippet,
  nativeEditorSelectedText,
  readOnly,
  resizable,
  canChangeDatabase,
  isNative,
  isRunnable,
  isRunning,
  isResultDirty,
  isShowingDataReference,
  isShowingSnippetSidebar,
  isShowingTemplateTagsSidebar,
  shouldDisableDatabase,
  shouldDisableItem,
  getItemTooltip,
  shouldShowLibrary,
  onBlur,
  onChange,
  onRunQuery,
  onToggleDataReference,
  onToggleSnippetSidebar,
  onToggleTemplateTagsSidebar,
  onCancelQuery,
  onInsertSnippet,
  onChangeModalSnippet,
  onChangeNativeEditorSelection,
  onOpenModal,
  editorHeight: editorHeightOverride,
  hideRunButton,
  hidePreview,
  hidePreviewQueryButton,
  topBarInnerContent,
  availableHeight,
  requiredFilter,
  editedQuestionId,
}: QueryEditorBodyProps) {
  const [isResizing, setIsResizing] = useState(false);
  const reportTimezone = useSetting("report-timezone-long");
  const editorHeight = useInitialEditorHeight(
    isNative,
    readOnly,
    editorHeightOverride,
  );

  const dataPickerOptions = useMemo(
    () => ({
      shouldDisableItem,
      getItemTooltip,
      shouldDisableDatabase,
      shouldShowLibrary,
    }),
    [
      shouldDisableItem,
      getItemTooltip,
      shouldDisableDatabase,
      shouldShowLibrary,
    ],
  );

  const databaseDisabledTooltip = useMemo(() => {
    if (!getItemTooltip) {
      return undefined;
    }
    return (database: QueryEditorDatabasePickerItem) =>
      getItemTooltip({
        id: database.id,
        model: "database",
        name: "",
      });
  }, [getItemTooltip]);

  const setQuestion = (newQuestion: Question) => {
    onChange(newQuestion);
    return Promise.resolve();
  };

  const handleNativeQueryChange = (newQuery: Lib.Query) => {
    onChange(question.setQuery(newQuery));
  };

  if (isNative) {
    return (
      <NativeQueryEditor
        className={cx(S.nativeQueryEditor, {
          [S.fullHeight]: readOnly || hidePreview,
        })}
        availableHeight={availableHeight}
        question={question}
        placeholder="SELECT * FROM TABLE_NAME"
        isInitiallyOpen
        isNativeEditorOpen
        readOnly={readOnly}
        resizable={resizable}
        canChangeDatabase={canChangeDatabase}
        isRunnable={isRunnable}
        isRunning={isRunning}
        isResultDirty={isResultDirty}
        isShowingDataReference={isShowingDataReference}
        isShowingSnippetSidebar={isShowingSnippetSidebar}
        isShowingTemplateTagsEditor={isShowingTemplateTagsSidebar}
        runQuery={hideRunButton ? undefined : onRunQuery}
        cancelQuery={onCancelQuery}
        databaseIsDisabled={shouldDisableDatabase}
        databaseDisabledTooltip={databaseDisabledTooltip}
        setQuery={handleNativeQueryChange}
        toggleDataReference={onToggleDataReference}
        toggleSnippetSidebar={onToggleSnippetSidebar}
        toggleTemplateTagsEditor={onToggleTemplateTagsSidebar}
        modalSnippet={modalSnippet}
        insertSnippet={onInsertSnippet}
        closeSnippetModal={() => onChangeModalSnippet(null)}
        setNativeEditorSelectedRange={onChangeNativeEditorSelection}
        nativeEditorSelectedText={nativeEditorSelectedText}
        onBlur={onBlur}
        onOpenModal={onOpenModal}
      >
        <NativeQueryEditor.TopBar leftContent={parametersList}>
          {topBarInnerContent}
          <NativeQueryEditor.Sidebar
            features={{
              ...NATIVE_EDITOR_SIDEBAR_FEATURES,
              previewQuery: !hidePreviewQueryButton,
            }}
          />
          <NativeQueryEditor.VisibilityToggler />
        </NativeQueryEditor.TopBar>
        {extraButton}
        {!readOnly && !hideRunButton && <NativeQueryEditor.RunButton />}
      </NativeQueryEditor>
    );
  }

  return (
    <ResizableBox
      axis="y"
      className={S.queryResizableBox}
      height={editorHeight}
      handle={<ResizeHandle />}
      resizeHandles={readOnly ? [] : ["s"]}
      onResizeStart={() => setIsResizing(true)}
      onResizeStop={() => setIsResizing(false)}
    >
      <Box w="100%" style={{ overflow: isResizing ? "hidden" : "auto" }}>
        <Notebook
          question={question}
          readOnly={readOnly}
          isDirty={false}
          isRunnable={false}
          isResultDirty={false}
          reportTimezone={reportTimezone}
          hasVisualizeButton={false}
          updateQuestion={setQuestion}
          runQuestionQuery={onRunQuery}
          dataPickerOptions={dataPickerOptions}
          requiredFilter={requiredFilter}
          editedQuestionId={editedQuestionId}
        />
        {!readOnly && !hideRunButton && isRunnable && !isResultDirty ? (
          <Box p="md" pos="absolute" right={0} bottom={0}>
            <RefreshButton
              isRunning={isRunning}
              runQuery={onRunQuery}
              cancelQuery={onCancelQuery}
            />
          </Box>
        ) : null}
      </Box>
    </ResizableBox>
  );
}

function getHeaderHeight(isNative: boolean) {
  if (isNative) {
    return HEADER_HEIGHT + NATIVE_HEADER_HEIGHT;
  }
  return HEADER_HEIGHT;
}

function useInitialEditorHeight(
  isNative: boolean,
  readOnly?: boolean,
  editorHeightOverride?: number,
) {
  const { height: windowHeight } = useWindowSize();
  const headerHeight = getHeaderHeight(isNative);
  const availableHeight = windowHeight - headerHeight;

  if (editorHeightOverride) {
    return editorHeightOverride;
  }

  if (readOnly) {
    // When read-only, we don't need to split the container to show the query visualization on the bottom
    return availableHeight;
  }

  // Let's make the preview initial height be half of the available height at most
  const previewInitialHeight = Math.min(
    availableHeight / 2,
    PREVIEW_MAX_INITIAL_HEIGHT,
  );

  return Math.min(
    availableHeight - previewInitialHeight,
    DEFAULT_EDITOR_HEIGHT,
  );
}
