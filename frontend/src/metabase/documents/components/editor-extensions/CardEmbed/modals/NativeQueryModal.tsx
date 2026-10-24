import { useElementSize } from "@mantine/hooks";
import {
  type ReactNode,
  useCallback,
  useEffect,
  useMemo,
  useState,
} from "react";
import { c, t } from "ttag";
import _ from "underscore";

import EmptyCodeResult from "assets/img/empty-states/code.svg";
import { datasetApi } from "metabase/api/dataset";
import { getErrorMessage as getResponseErrorMessage } from "metabase/api/utils";
import { ErrorMessage } from "metabase/common/components/ErrorMessage";
import {
  type NotebookResult,
  formatResultReference,
  getReferencedResults,
  resolveResultReferences,
  toResultReferences,
  useNotebookResults,
} from "metabase/common/notebook-results";
import { useUserMetabotPermissions } from "metabase/metabot/hooks";
import { getMetabotVisible } from "metabase/metabot/state";
import { useQuestionFromCardBuilder } from "metabase/metadata-store";
import { defaultClickActionMode } from "metabase/querying/click-actions/lib/modes";
import { DataReference } from "metabase/querying/components/DataReference/DataReference";
import type { DataReferenceItem } from "metabase/querying/components/DataReference/types";
import { NativeQueryEditor } from "metabase/querying/components/NativeQueryEditor";
import { useDispatch, useSelector } from "metabase/redux";
import { useEditorHost } from "metabase/rich_text_editing/tiptap/EditorHost";
import {
  Box,
  Button,
  Code,
  Flex,
  Loader,
  Modal,
  Stack,
  Text,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";
import { isMac } from "metabase/utils/browser";
import Visualization from "metabase/visualizations/components/Visualization";
import NoResultsView from "metabase/visualizations/components/Visualization/NoResultsView/NoResultsView";
import { createRawSeries } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type NativeQuery from "metabase-lib/v1/queries/NativeQuery";
import type { Card, DatabaseId, Dataset, RawSeries } from "metabase-types/api";

import S from "./NativeQueryModal.module.css";

interface NativeQueryModalProps {
  card: Card;
  isOpen: boolean;
  onClose: () => void;
  onSave: (result: { card_id: number }) => void;
  initialDataset?: Dataset;
  /** "inline" renders the editor in place, e.g. in a document, instead of in a modal. */
  variant?: QueryEditorVariant;
}

export type QueryEditorVariant = "modal" | "inline";

type QueryEditorFrameProps = {
  variant: QueryEditorVariant;
  isOpen: boolean;
  title: string;
  onClose: () => void;
  children: ReactNode;
};

/** A modal, or a framed block that sits in the page. */
export const QueryEditorFrame = ({
  variant,
  isOpen,
  title,
  onClose,
  children,
}: QueryEditorFrameProps) =>
  variant === "inline" ? (
    <Box className={S.inlineFrame}>{children}</Box>
  ) : (
    <Modal
      opened={isOpen}
      onClose={onClose}
      size="95%"
      title={title}
      padding="xl"
      classNames={{
        content: S.modalContent,
        body: S.modalBody,
      }}
    >
      {children}
    </Modal>
  );

const MODAL_SIDEBAR_FEATURES = {
  dataReference: true,
  variables: false,
  snippets: false,
  formatQuery: false,
} as const;

const rewriteSql = (
  question: Question,
  rewrite: (sql: string) => string,
): Question => {
  const query = question.query();
  if (!Lib.queryDisplayInfo(query).isNative) {
    return question;
  }
  const sql = Lib.rawNativeQuery(query);
  const rewrittenSql = rewrite(sql);
  return rewrittenSql === sql
    ? question
    : question.setQuery(Lib.withNativeQuery(query, rewrittenSql));
};

// Referenced results only resolve against their own database.
const withReferencedDatabase = (
  question: Question,
  results: NotebookResult[],
): Question => {
  const query = question.query();
  if (!Lib.queryDisplayInfo(query).isNative) {
    return question;
  }
  const databaseIds = _.uniq(
    getReferencedResults(Lib.rawNativeQuery(query), results).flatMap((result) =>
      result.databaseId != null ? [result.databaseId] : [],
    ),
  );
  const [databaseId] = databaseIds;
  if (databaseIds.length !== 1 || databaseId === question.databaseId()) {
    return question;
  }
  return question.setDatasetQuery({
    ...question.datasetQuery(),
    database: databaseId,
  });
};

const getRunQueryShortcut = () => (isMac() ? t`⌘ + return` : t`Ctrl + enter`);

const isFailedDataset = (dataset: Dataset | null | undefined): boolean => {
  return !!(dataset?.error || dataset?.status === "failed");
};

const hasEmptyResults = (dataset: Dataset | null | undefined): boolean => {
  return (
    !isFailedDataset(dataset) &&
    !!dataset?.data &&
    Array.isArray(dataset.data.rows) &&
    dataset.data.rows.length === 0
  );
};

const getErrorMessage = (
  failedDataset: Dataset | null | undefined,
  queryError: unknown,
): string => {
  if (failedDataset?.error) {
    return getResponseErrorMessage(
      failedDataset.error,
      t`Query execution failed`,
    );
  }
  if (typeof queryError === "object" && queryError && "message" in queryError) {
    return String(queryError.message);
  }
  return t`An error occurred while running your query. Please check your query and try again.`;
};

const QueryExecutionEmptyState = ({
  hasInitialData,
}: {
  hasInitialData: boolean;
}) => {
  if (hasInitialData) {
    return <NoResultsView />;
  }

  const keyboardShortcut = getRunQueryShortcut();

  return (
    <Flex w="100%" h="100%" align="center" justify="center">
      <Stack maw="25rem" gap={0} ta="center" align="center">
        <Box maw="3rem" mb="0.75rem">
          <img src={EmptyCodeResult} alt="Code prompt icon" />
        </Box>
        <Text c="text-secondary">
          {c("{0} refers to the keyboard shortcut")
            .jt`To run your code, click on the Run button or type ${(
            <b key="shortcut">({keyboardShortcut})</b>
          )}`}
        </Text>
        <Text c="text-secondary">{t`Here's where your results will appear`}</Text>
      </Stack>
    </Flex>
  );
};

export const NativeQueryModal = ({
  card,
  isOpen,
  onClose,
  onSave,
  initialDataset,
  variant = "modal",
}: NativeQueryModalProps) => {
  const dispatch = useDispatch();
  const host = useEditorHost();
  const buildQuestion = useQuestionFromCardBuilder();
  const allNotebookResults = useNotebookResults();
  const notebookResults = useMemo(
    () => allNotebookResults.filter((result) => result.cardId !== card?.id),
    [allNotebookResults, card?.id],
  );

  const [modifiedQuestion, setModifiedQuestion] = useState<Question | null>(
    null,
  );
  const [hasExecutedQuery, setHasExecutedQuery] = useState(false);
  const [isShowingTemplateTagsEditor, setIsShowingTemplateTagsEditor] =
    useState(false);
  const [isShowingDataReference, setIsShowingDataReference] = useState(false);
  const isMetabotSidebarOpen = useSelector((state) =>
    getMetabotVisible(state, "omnibot"),
  );
  const { hasSqlGenerationAccess } = useUserMetabotPermissions();
  const [dataReferenceStack, setDataReferenceStack] = useState<
    DataReferenceItem[]
  >([]);

  const [
    triggerQuery,
    { data: queryResult, isLoading, isFetching, error: queryError, reset },
  ] = datasetApi.useLazyGetAdhocQueryQuery();

  const [currentQueryPromise, setCurrentQueryPromise] = useState<ReturnType<
    typeof triggerQuery
  > | null>(null);

  const { ref: mainRef, height: totalHeight } = useElementSize();

  const isQueryRunning = isLoading || isFetching;

  const datasetToUse =
    queryResult || (!hasExecutedQuery ? initialDataset : null);
  const failedDataset = isFailedDataset(datasetToUse) ? datasetToUse : null;

  const isNewQuestion = !card?.id;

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
      // Show references to other charts in the document by their aliases.
      setModifiedQuestion(
        rewriteSql(baseQuestion, (sql) =>
          toResultReferences(sql, notebookResults),
        ),
      );
    }
    return baseQuestion;
  }, [card, buildQuestion, isOpen, modifiedQuestion, notebookResults]);

  const canSave =
    modifiedQuestion &&
    Lib.canSave(modifiedQuestion.query(), modifiedQuestion.type());

  useEffect(() => {
    if (isOpen) {
      setHasExecutedQuery(false);
    } else {
      // Clean up any running queries when modal closes
      if (currentQueryPromise) {
        currentQueryPromise.abort();
        setCurrentQueryPromise(null);
      }
    }
  }, [isOpen, currentQueryPromise]);

  const setDatasetQuery = useCallback(
    async (query: NativeQuery) => {
      if (!modifiedQuestion) {
        return modifiedQuestion;
      }

      const datasetQuery = query.datasetQuery();
      const newQuestion = modifiedQuestion.setDatasetQuery(datasetQuery);
      setModifiedQuestion(newQuestion);
      return newQuestion;
    },
    [modifiedQuestion],
  );

  const handleRunQuery = useCallback(() => {
    if (!modifiedQuestion) {
      return;
    }

    reset();

    const questionWithDatabase = withReferencedDatabase(
      modifiedQuestion,
      notebookResults,
    );
    if (questionWithDatabase !== modifiedQuestion) {
      setModifiedQuestion(questionWithDatabase);
    }
    const datasetQuery = rewriteSql(questionWithDatabase, (sql) =>
      resolveResultReferences(sql, notebookResults),
    ).datasetQuery();
    const queryPromise = triggerQuery(datasetQuery);
    setCurrentQueryPromise(queryPromise);
    setHasExecutedQuery(true);
  }, [modifiedQuestion, triggerQuery, reset, notebookResults]);

  const handleCancelQuery = useCallback(() => {
    if (currentQueryPromise) {
      currentQueryPromise.abort();
      setCurrentQueryPromise(null);
    }
  }, [currentQueryPromise]);

  const editedQuestion = modifiedQuestion;
  const handleSave = useCallback(() => {
    if (!editedQuestion) {
      return;
    }
    const modifiedQuestion = rewriteSql(
      withReferencedDatabase(editedQuestion, notebookResults),
      (sql) => resolveResultReferences(sql, notebookResults),
    );

    const newCardId = host.actions.generateDraftCardId();
    if (!isNewQuestion) {
      const modifiedData = {
        dataset_query: modifiedQuestion.datasetQuery(),
        display: modifiedQuestion.display(),
        visualization_settings:
          modifiedQuestion.card().visualization_settings ?? {},
      };

      dispatch(
        host.actions.createDraftCard({
          originalCard: card,
          modifiedData,
          draftId: newCardId,
        }),
      );
    } else {
      const dataset_query = modifiedQuestion.datasetQuery();
      const name =
        modifiedQuestion.displayName() ||
        modifiedQuestion.generateQueryDescription() ||
        t`New question`;

      const modifiedData = {
        name,
        database_id: dataset_query.database || undefined,
        dataset_query: dataset_query,
        display: modifiedQuestion.display(),
        visualization_settings:
          modifiedQuestion.card().visualization_settings ?? {},
      };

      dispatch(
        host.actions.createDraftCard({
          originalCard: undefined,
          modifiedData,
          draftId: newCardId,
        }),
      );
    }

    onSave({ card_id: newCardId });
    if (variant === "modal") {
      onClose();
    }
  }, [
    variant,
    editedQuestion,
    notebookResults,
    isNewQuestion,
    onSave,
    onClose,
    dispatch,
    card,
    host.actions,
  ]);

  const rawSeries = useMemo<RawSeries | null>(() => {
    if (!modifiedQuestion || !datasetToUse || failedDataset) {
      return null;
    }

    const visualizationCard = {
      ...modifiedQuestion.card(),
      display: "table" as const,
      visualization_settings: {
        ...modifiedQuestion.card().visualization_settings,
        "table.pivot": false,
        "table.columns": undefined,
      },
    };

    return createRawSeries({
      card: visualizationCard,
      queryResult: datasetToUse,
      datasetQuery: modifiedQuestion.datasetQuery(),
    });
  }, [modifiedQuestion, datasetToUse, failedDataset]);

  if (!question || !modifiedQuestion) {
    return (
      <QueryEditorFrame
        variant={variant}
        isOpen={isOpen}
        title={t`Edit SQL Query`}
        onClose={onClose}
      >
        <Flex h="400px" align="center" justify="center">
          <Loader size="lg" />
        </Flex>
      </QueryEditorFrame>
    );
  }

  const nativeQuery =
    modifiedQuestion?.legacyNativeQuery() ??
    question?.legacyNativeQuery() ??
    null;

  return (
    <QueryEditorFrame
      variant={variant}
      isOpen={isOpen}
      title={t`Edit SQL Query`}
      onClose={onClose}
    >
      <Flex h="100%" direction="column">
        <Flex flex={1} direction="row" mih={0} className={S.mainContent}>
          <Flex
            flex={1}
            direction="column"
            mih={0}
            miw={0}
            className={S.mainContent}
            ref={mainRef}
          >
            <Box pos="relative" className={S.editorContainer}>
              {nativeQuery && (
                <NativeQueryEditor
                  question={modifiedQuestion}
                  query={nativeQuery}
                  isNativeEditorOpen
                  isInitiallyOpen
                  canAutoOpenDataReference={!isMetabotSidebarOpen}
                  hasSqlGenerationAccess={hasSqlGenerationAccess}
                  availableHeight={totalHeight}
                  isRunnable
                  isRunning={isQueryRunning}
                  isResultDirty={false}
                  isShowingDataReference={isShowingDataReference}
                  isShowingTemplateTagsEditor={isShowingTemplateTagsEditor}
                  isShowingSnippetSidebar={false}
                  setDatasetQuery={setDatasetQuery}
                  runQuery={handleRunQuery}
                  cancelQuery={handleCancelQuery}
                  toggleTemplateTagsEditor={() =>
                    setIsShowingTemplateTagsEditor(!isShowingTemplateTagsEditor)
                  }
                  toggleDataReference={() => {
                    if (!isShowingDataReference && modifiedQuestion) {
                      const databaseId = modifiedQuestion.databaseId();
                      if (databaseId) {
                        setDataReferenceStack([
                          { type: "database", id: databaseId },
                        ]);
                      }
                    }
                    setIsShowingDataReference(!isShowingDataReference);
                  }}
                  canChangeDatabase
                  onSetDatabaseId={(databaseId: DatabaseId) => {
                    if (!modifiedQuestion) {
                      return;
                    }

                    const updatedDatasetQuery = {
                      ...modifiedQuestion.datasetQuery(),
                      database: databaseId,
                    };
                    const newQuestion =
                      modifiedQuestion.setDatasetQuery(updatedDatasetQuery);
                    setModifiedQuestion(newQuestion);
                  }}
                  resizable
                >
                  <NativeQueryEditor.TopBar>
                    <NativeQueryEditor.Sidebar
                      features={MODAL_SIDEBAR_FEATURES}
                    />
                  </NativeQueryEditor.TopBar>
                  <NativeQueryEditor.RunButton />
                </NativeQueryEditor>
              )}
            </Box>

            <Flex
              id="results-container"
              flex={1}
              direction="column"
              mih={0}
              pt="0.25rem"
              pos="relative"
              className={S.resultsContainer}
            >
              {isQueryRunning ? (
                <Flex h="100%" align="center" justify="center">
                  <Loader size="lg" />
                </Flex>
              ) : failedDataset || queryError ? (
                <Flex h="100%" className={S.errorContainer}>
                  <ErrorMessage
                    type="serverError"
                    title={t`Query execution failed`}
                    message={getErrorMessage(failedDataset, queryError)}
                    action={null}
                    className={S.errorMessage}
                  />
                </Flex>
              ) : hasEmptyResults(datasetToUse) ? (
                <QueryExecutionEmptyState hasInitialData={!!datasetToUse} />
              ) : rawSeries ? (
                <Box flex={1} mih="300px">
                  <Visualization
                    rawSeries={rawSeries}
                    mode={defaultClickActionMode}
                    onChangeCardAndRun={() => {}}
                    getExtraDataForClick={() => ({})}
                    isEditing={false}
                    isDashboard={false}
                    showTitle={false}
                  />
                </Box>
              ) : (
                <QueryExecutionEmptyState hasInitialData={false} />
              )}
            </Flex>
          </Flex>

          {isShowingDataReference && modifiedQuestion && (
            <Box
              w="350px"
              miw="350px"
              bg="background_page-primary"
              className={S.dataReferenceSidebar}
            >
              <DataReference
                dataReferenceStack={dataReferenceStack}
                databaseId={modifiedQuestion.databaseId() ?? undefined}
                onClose={() => setIsShowingDataReference(false)}
                popDataReferenceStack={() => {
                  if (dataReferenceStack.length === 1) {
                    setIsShowingDataReference(false);
                  } else {
                    setDataReferenceStack(dataReferenceStack.slice(0, -1));
                  }
                }}
                pushDataReferenceStack={(item: DataReferenceItem) => {
                  setDataReferenceStack([...dataReferenceStack, item]);
                }}
              />
            </Box>
          )}
        </Flex>

        <Flex
          pos="sticky"
          bottom={0}
          justify="flex-end"
          align="center"
          gap="0.5rem"
          p="1rem"
          bg="background_page-primary"
          className={S.footer}
        >
          <NotebookResultReferences
            aliases={notebookResults.map((result) => result.alias)}
          />
          <Button variant="subtle" color="neutral" onClick={onClose}>
            {t`Cancel`}
          </Button>
          <Button
            variant="filled"
            onClick={handleSave}
            disabled={!canSave || !modifiedQuestion}
          >
            {t`Save and use`}
          </Button>
        </Flex>
      </Flex>
    </QueryEditorFrame>
  );
};

/** Lists the document's other charts that this query can build on. */
const NotebookResultReferences = ({ aliases }: { aliases: string[] }) => {
  const [copiedAlias, setCopiedAlias] = useState<string | null>(null);

  if (aliases.length === 0) {
    return null;
  }

  const handleCopy = async (alias: string) => {
    await navigator.clipboard?.writeText(formatResultReference(alias));
    setCopiedAlias(alias);
  };

  return (
    <Flex mr="auto" align="center" gap="xs" wrap="wrap" miw={0}>
      <Text c="text-secondary" fz="sm" mr="xs">
        {t`Notebook results:`}
      </Text>
      {aliases.map((alias) => (
        <Tooltip
          key={alias}
          label={
            copiedAlias === alias
              ? t`Copied`
              : t`Copy ${formatResultReference(alias)}`
          }
        >
          <UnstyledButton
            className={S.resultReference}
            onClick={() => handleCopy(alias)}
            onMouseLeave={() => setCopiedAlias(null)}
          >
            <Code>{formatResultReference(alias)}</Code>
          </UnstyledButton>
        </Tooltip>
      ))}
    </Flex>
  );
};
