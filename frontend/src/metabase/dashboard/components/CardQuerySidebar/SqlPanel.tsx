import cx from "classnames";
import { useMemo, useState } from "react";
import { t } from "ttag";

import tableImage from "assets/img/empty-states/visualizations/pivot.svg?url";
import { useListDatabasesQuery } from "metabase/api";
import {
  selectQuestionFromCardBuilder,
  useMetadataProvider,
} from "metabase/metadata-store";
import { TemplateTagsSidebar } from "metabase/parameters/components/TemplateTagsSidebar";
import { defaultClickActionMode } from "metabase/querying/click-actions/lib/modes";
import { CodeMirrorEditor } from "metabase/querying/components/CodeMirrorEditor/CodeMirrorEditor";
import { DataReference } from "metabase/querying/components/DataReference/DataReference";
import { NativeQueryEditorRunButton } from "metabase/querying/components/NativeQueryEditor/NativeQueryEditorRunButton/NativeQueryEditorRunButton";
import { SnippetSidebar } from "metabase/querying/components/SnippetSidebar/SnippetSidebar";
import { useDispatch, useSelector } from "metabase/redux";
import {
  ActionIcon,
  Box,
  Button,
  Flex,
  Icon,
  SegmentedControl,
  Select,
  Text,
} from "metabase/ui";
import { METAKEY } from "metabase/utils/browser";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import Visualization from "metabase/visualizations/components/Visualization";
import { createRawSeries, visualizations } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import type {
  Card,
  CardDisplayType,
  CollectionId,
  DashboardCard,
  DatabaseId,
  Dataset,
  IconName,
  RawSeries,
  RowValue,
  TemplateTag,
  VisualizationDisplay,
} from "metabase-types/api";

import { setDashCardAttributes } from "../../actions/core";
import { openAddQuestionSidebar } from "../../actions/ui";
import {
  getDashCardById,
  getDashcardData,
  getLoadingDashCards,
} from "../../selectors";

import QueryS from "./CardQuerySidebar.module.css";
import S from "./SqlPanel.module.css";
import { applySqlCard, dismissSqlCard } from "./actions";
import { getDefaultSqlDisplay } from "./sql-default-display";
import {
  updateStandaloneDashCard,
  useStandaloneCard,
} from "./standalone-cards";
import { isNativeDatasetQuery } from "./summarized-query";

/** What the panel shows under its top rows: the SQL, or one of the SQL editor's helpers */
type SqlView = "sql" | "reference" | "snippets" | "variables";

type DataReferenceStack = Parameters<
  typeof DataReference
>[0]["dataReferenceStack"];

/** The SQL that the editor starts from, and its variables when the card has them already */
type Seed = { sql: string; tags: TemplateTag[] | null };

/**
 * PROTOTYPE: the SQL editor of a card, in the card's side panel (Version C). It has what the
 * app's SQL editor has — the database, the data reference, snippets, variables, "Run" — laid
 * out for a narrow panel. "Expand" lets it take the place of the dashboard: the card's chart on
 * the left half, the editor on the right. "Run" (or ⌘↵) puts the SQL on the card and shows the
 * result there. "Ask AI" is drawn only.
 * Figma: "Replace the visualizer", nodes 210:15694 and 219:2607 (expanded).
 */
export function SqlPanel({
  dashcard,
  isNew,
}: {
  dashcard: DashboardCard;
  /** The card was just made for this query, by "New > SQL query" */
  isNew: boolean;
}) {
  const dispatch = useDispatch();
  const dashcardId = dashcard.id;
  // the card as it was when the panel opened: "Dismiss" goes back to it
  const [original] = useState(dashcard);
  const buildQuestion = useSelector((state) =>
    selectQuestionFromCardBuilder(state),
  );
  const originalQuery = useMemo(
    () =>
      isQuestionDashCard(original) &&
      isNativeDatasetQuery(original.card.dataset_query)
        ? buildQuestion(original.card).query()
        : null,
    [original, buildQuestion],
  );

  const { data: databaseList } = useListDatabasesQuery();
  const databases = (databaseList?.data ?? []).filter(
    (database) => database.native_permissions === "write",
  );
  const [pickedDatabaseId, setPickedDatabaseId] = useState<DatabaseId | null>(
    originalQuery == null ? null : Lib.databaseID(originalQuery),
  );
  const databaseId = pickedDatabaseId ?? databases[0]?.id ?? null;
  const metadataProvider = useMetadataProvider(databaseId);

  const [seed, setSeed] = useState<Seed>(() =>
    originalQuery == null
      ? { sql: "", tags: null }
      : {
          sql: Lib.rawNativeQuery(originalQuery),
          tags: Lib.templateTags(originalQuery),
        },
  );
  // the query as the person has changed it since the seed
  const [editedQuery, setEditedQuery] = useState<Lib.Query | null>(null);
  const seedQuery = useMemo(() => {
    if (databaseId == null) {
      return null;
    }
    const query = Lib.nativeQuery(databaseId, metadataProvider, seed.sql);
    return seed.tags == null ? query : Lib.withTemplateTags(query, seed.tags);
  }, [databaseId, metadataProvider, seed]);
  const query = editedQuery ?? seedQuery;
  const sql = query == null ? "" : Lib.rawNativeQuery(query);

  // `null` until the card has a result: "Run" then shows as not run yet
  const [lastRunSql, setLastRunSql] = useState(
    originalQuery == null ? null : seed.sql,
  );
  const [view, setView] = useState<SqlView>("sql");
  const [isExpanded, setIsExpanded] = useState(false);
  const [referenceStack, setReferenceStack] = useState<DataReferenceStack>([]);
  const [snippetCollectionId, setSnippetCollectionId] =
    useState<CollectionId | null>(null);
  const [parameterValues, setParameterValues] = useState<
    Record<string, RowValue>
  >({});

  const question = useMemo(
    () =>
      query == null
        ? null
        : buildQuestion({
            display: "table",
            visualization_settings: {},
            dataset_query: Lib.toJsQuery(query),
          }),
    [query, buildQuestion],
  );

  const isRunning = useSelector((state) =>
    getLoadingDashCards(state).loadingIds.includes(dashcardId),
  );
  // the error of the card's last run, as the database returned it: the card only says it failed
  const runError = useSelector((state) => {
    // the result of the card's current question only: a replaced one keeps its old result
    const current = getDashCardById(state, dashcardId);
    const cardId =
      current != null && isQuestionDashCard(current) ? current.card.id : null;
    const result =
      cardId == null ? null : getDashcardData(state, dashcardId)?.[cardId];
    const error: unknown =
      result != null && "error" in result ? result.error : null;
    return typeof error === "string" ? error : null;
  });

  const canRun = query != null && sql.trim().length > 0;
  const isDirty = sql !== lastRunSql;

  const handleRun = () => {
    if (query != null && canRun) {
      setLastRunSql(sql);
      dispatch(
        applySqlCard({
          dashcardId,
          datasetQuery: Lib.toJsQuery(query),
          name: t`New native query`,
          picksDisplay: true,
        }),
      );
    }
  };

  const handleChangeSql = (nextSql: string) => {
    if (query != null) {
      setEditedQuery(Lib.withNativeQuery(query, nextSql));
    }
  };

  // a query belongs to its database: the SQL and its variables move over to the new one
  const handleChangeDatabase = (value: string | null) => {
    if (value == null) {
      return;
    }
    setSeed({ sql, tags: query == null ? null : Lib.templateTags(query) });
    setEditedQuery(null);
    setPickedDatabaseId(Number(value));
  };

  const handleDone = () => {
    if (canRun && isDirty) {
      handleRun();
    }
    // the dashboard stays in editing, ready for the next card
    dispatch(openAddQuestionSidebar());
  };

  const handleDismiss = () =>
    dispatch(dismissSqlCard({ original, removesCard: isNew }));

  // Back goes to the "Add" panel and keeps the work, as "Done" does. A new card that never got
  // a query has nothing to keep: it goes away, so that no empty card is left behind.
  const handleBack = () => {
    const isEmptyNewCard = isNew && !isQuestionDashCard(dashcard) && !canRun;
    if (isEmptyNewCard) {
      handleDismiss();
      return;
    }
    if (canRun && isDirty) {
      handleRun();
    }
    dispatch(openAddQuestionSidebar());
  };

  const showSql = () => setView("sql");
  const title =
    isNew || !isQuestionDashCard(dashcard)
      ? t`New native query`
      : dashcard.card.name;

  return (
    <Box
      component="aside"
      className={cx(S.Panel, { [S.isExpanded]: isExpanded })}
      data-testid="card-query-sidebar"
    >
      <Flex className={S.Header}>
        <Flex align="center" gap="xs" miw={0}>
          <ActionIcon
            className={S.HeaderButton}
            variant="subtle"
            aria-label={t`Back`}
            onClick={handleBack}
          >
            <Icon name="arrow_left" />
          </ActionIcon>
          <Text className={S.Title}>{title}</Text>
        </Flex>
        <ActionIcon
          className={S.HeaderButton}
          variant="subtle"
          aria-label={isExpanded ? t`Collapse` : t`Expand`}
          onClick={() => setIsExpanded((value) => !value)}
        >
          <Icon name={isExpanded ? "contract" : "expand"} />
        </ActionIcon>
      </Flex>

      <Box className={S.Main}>
        {isExpanded && (
          <Box className={S.Chart}>
            <QueryResult dashcard={dashcard} />
          </Box>
        )}
        <Box className={S.Editor}>
          <Box className={S.Controls}>
            <Select
              className={S.Database}
              aria-label={t`Database`}
              placeholder={t`Pick a database`}
              leftSection={<Icon name="database" size={12} />}
              value={databaseId == null ? null : String(databaseId)}
              data={databases.map((database) => ({
                value: String(database.id),
                label: database.name,
              }))}
              onChange={handleChangeDatabase}
            />
            <SegmentedControl
              className={S.Views}
              fullWidth
              aria-label={t`SQL editor views`}
              value={view}
              data={[
                {
                  value: "sql" as const,
                  ariaLabel: t`SQL`,
                  icon: <Icon name="sql" />,
                  withTooltip: true,
                },
                {
                  value: "reference" as const,
                  ariaLabel: t`Data reference`,
                  icon: <Icon name="reference" />,
                  withTooltip: true,
                },
                {
                  value: "snippets" as const,
                  ariaLabel: t`SQL snippets`,
                  icon: <Icon name="snippet" />,
                  withTooltip: true,
                },
                {
                  value: "variables" as const,
                  ariaLabel: t`Variables`,
                  icon: <Icon name="variable" />,
                  withTooltip: true,
                },
              ]}
              onChange={setView}
            />
            {/* PROTOTYPE: drawn only; generating SQL comes later */}
            <Button>{t`Ask AI`}</Button>
          </Box>

          {view === "sql" && (
            <Box className={S.Body} data-testid="sql-query-editor">
              <Box className={S.Code}>
                {query != null ? (
                  <>
                    <Box className={S.CodeScroll}>
                      <CodeMirrorEditor
                        query={query}
                        placeholder={t`Press ${METAKEY} + Shift + i to have SQL generated for you.`}
                        onChange={handleChangeSql}
                        onRunQuery={handleRun}
                      />
                    </Box>
                    <Box className={S.Run}>
                      <NativeQueryEditorRunButton
                        isRunnable={canRun}
                        isRunning={isRunning}
                        isResultDirty={isDirty}
                        runQuery={handleRun}
                        // PROTOTYPE: a run can't be stopped from here yet
                        cancelQuery={() => undefined}
                      />
                    </Box>
                  </>
                ) : (
                  <Text c="text-secondary" p="md">
                    {t`You can't write SQL for any database.`}
                  </Text>
                )}
              </Box>
              {runError != null && (
                <Text className={QueryS.SqlError} data-testid="sql-query-error">
                  {runError}
                </Text>
              )}
            </Box>
          )}

          {view === "reference" && (
            <Box className={S.Reference}>
              <DataReference
                dataReferenceStack={referenceStack}
                pushDataReferenceStack={(item) =>
                  setReferenceStack((stack) => [...stack, item])
                }
                popDataReferenceStack={() =>
                  setReferenceStack((stack) => stack.slice(0, -1))
                }
                databaseId={databaseId ?? undefined}
                onClose={showSql}
              />
            </Box>
          )}

          {view === "snippets" && (
            <Box className={S.Reference}>
              <SnippetSidebar
                snippetCollectionId={snippetCollectionId}
                setSnippetCollectionId={setSnippetCollectionId}
                insertSnippet={(snippet) => {
                  handleChangeSql(`${sql}{{snippet: ${snippet.name}}}`);
                  showSql();
                }}
                // PROTOTYPE: snippets are picked here; they are made and changed in the SQL editor
                setModalSnippet={() => undefined}
                openSnippetModalWithSelectedText={() => undefined}
                onClose={showSql}
              />
            </Box>
          )}

          {view === "variables" && query != null && question != null && (
            <Box className={S.Reference}>
              <TemplateTagsSidebar
                question={question}
                query={query}
                parameterValues={parameterValues}
                setParameterValues={setParameterValues}
                onChangeQuery={setEditedQuery}
                onClose={showSql}
              />
            </Box>
          )}

          <Flex className={S.Footer}>
            <Button
              flex={1}
              variant="subtle"
              color="neutral"
              onClick={handleDismiss}
            >{t`Dismiss`}</Button>
            <Button
              flex={1}
              variant="light"
              onClick={handleDone}
            >{t`Done`}</Button>
          </Flex>
        </Box>
      </Box>
    </Box>
  );
}

/** What the result box shows: the rows as they came, or the card's chart */
type ResultMode = "table" | "chart";

/**
 * Next to an expanded query editor: what the card's query returned, as a table or as the card's
 * chart, with a switch between the two below. Until there is a result, the table picture of the
 * question page's empty states.
 */
export function QueryResult({ dashcard }: { dashcard: DashboardCard }) {
  const card = isQuestionDashCard(dashcard) ? dashcard.card : null;
  // a standalone card, e.g. a chart in a document, has its results outside the dashboard
  const standaloneCard = useStandaloneCard(dashcard.id);
  const dashboardResult = useSelector((state) =>
    card == null ? null : getDashcardData(state, dashcard.id)?.[card.id],
  );
  const result =
    standaloneCard != null && card != null
      ? standaloneCard.data[card.id]
      : dashboardResult;
  const data =
    result != null && !("error" in result && result.error) ? result.data : null;
  const dispatch = useDispatch();
  const hasChart = card != null && card.display !== "table";
  // `null`: the chart when the card has one, as the result is there to be seen at once
  const [pickedMode, setPickedMode] = useState<ResultMode | null>(null);
  const mode = hasChart ? (pickedMode ?? "chart") : "table";
  const rawSeries = useMemo<RawSeries | null>(() => {
    if (card == null || result == null || data == null) {
      return null;
    }
    // the table shows the rows as they came, whatever the card's chart is
    const shownCard =
      mode === "table"
        ? {
            ...card,
            display: "table" as const,
            visualization_settings: {
              ...card.visualization_settings,
              "table.pivot": false,
            },
          }
        : card;
    return createRawSeries({ card: shownCard, queryResult: result });
  }, [card, result, data, mode]);

  const handleChangeMode = (nextMode: ResultMode) => {
    setPickedMode(nextMode);
    // a card that is a table becomes a chart when the person asks for one
    if (nextMode === "chart" && card != null && result != null && !hasChart) {
      const attributes = {
        card: { ...card, display: getChartDisplay(card, result) },
      };
      if (standaloneCard != null) {
        updateStandaloneDashCard(dashcard.id, attributes);
      } else {
        dispatch(setDashCardAttributes({ id: dashcard.id, attributes }));
      }
    }
  };

  return (
    <>
      <Box className={S.Result} data-testid="sql-query-result">
        {data == null || rawSeries == null ? (
          <Flex w="100%" h="100%" align="center" justify="center">
            <img className={S.EmptyResult} src={tableImage} alt="" />
          </Flex>
        ) : (
          <Box className={cx(S.ResultChart, { [S.isTable]: mode === "table" })}>
            <Visualization
              key={mode}
              rawSeries={rawSeries}
              mode={defaultClickActionMode}
              onChangeCardAndRun={() => undefined}
              getExtraDataForClick={() => ({})}
              isEditing={false}
              isDashboard={false}
              showTitle={false}
            />
          </Box>
        )}
      </Box>
      <SegmentedControl
        className={S.ResultModes}
        aria-label={t`Result view`}
        value={mode}
        itemPaddingX="lg"
        data={[
          {
            value: "table" as const,
            ariaLabel: t`Table`,
            icon: <Icon name="table2" />,
            withTooltip: true,
          },
          {
            value: "chart" as const,
            ariaLabel: t`Chart`,
            icon: (
              <Icon name={hasChart ? getChartIcon(card.display) : "line"} />
            ),
            withTooltip: true,
            disabled: data == null,
          },
        ]}
        onChange={handleChangeMode}
      />
    </>
  );
}

/**
 * The chart that a card which is a table turns into: the one that suits the result, or a bar
 * chart when the result suits none, so that the person sees what the chart needs.
 */
function getChartDisplay(card: Card, result: Dataset): CardDisplayType {
  const display = getDefaultSqlDisplay(card, result);
  return display === "table" ? "bar" : display;
}

const getChartIcon = (display: VisualizationDisplay): IconName =>
  visualizations.get(display)?.iconName ?? "line";
