import { useMemo, useState } from "react";
import { t } from "ttag";

import { useListDatabasesQuery } from "metabase/api";
import { useMetadataProvider } from "metabase/metadata-store";
import { CodeMirrorEditor } from "metabase/querying/components/CodeMirrorEditor/CodeMirrorEditor";
import { useDispatch, useSelector } from "metabase/redux";
import { Box, Button, Flex, Select, Text } from "metabase/ui";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import * as Lib from "metabase-lib";
import type { Card, DashCardId, DatabaseId } from "metabase-types/api";

import { getDashCardById, getDashcardData } from "../../selectors";

import S from "./CardQuerySidebar.module.css";
import { applySqlCard } from "./actions";

/** The database and the SQL of a card's query, as the API returns it */
function readSqlQuery(datasetQuery: unknown) {
  if (typeof datasetQuery !== "object" || datasetQuery == null) {
    return null;
  }
  const database: unknown =
    "database" in datasetQuery ? datasetQuery.database : null;
  const stages: unknown = "stages" in datasetQuery ? datasetQuery.stages : null;
  const stageList: unknown[] = Array.isArray(stages) ? stages : [];
  const stage = stageList[0];
  const sql: unknown =
    typeof stage === "object" && stage != null && "native" in stage
      ? stage.native
      : null;
  return typeof database === "number"
    ? { databaseId: database, sql: typeof sql === "string" ? sql : "" }
    : null;
}

/**
 * PROTOTYPE: a card's SQL, written in the card's panel. "Run" (or ⌘↵) puts it on the card and
 * shows the result there. The database is one the person can write SQL for.
 */
export function SqlQueryEditor({
  dashcardId,
  card,
}: {
  dashcardId: DashCardId;
  /** The card's question, when it is a SQL card already */
  card: Card | undefined;
}) {
  const dispatch = useDispatch();
  const initial = useMemo(
    () => (card == null ? null : readSqlQuery(card.dataset_query)),
    [card],
  );
  const { data: databaseList } = useListDatabasesQuery();
  const databases = (databaseList?.data ?? []).filter(
    (database) => database.native_permissions === "write",
  );
  const [pickedDatabaseId, setPickedDatabaseId] = useState<DatabaseId | null>(
    initial?.databaseId ?? null,
  );
  const databaseId = pickedDatabaseId ?? databases[0]?.id ?? null;
  const [sql, setSql] = useState(initial?.sql ?? "");
  const metadataProvider = useMetadataProvider(databaseId);
  const query = useMemo(
    () =>
      databaseId == null
        ? null
        : Lib.nativeQuery(databaseId, metadataProvider, sql),
    [databaseId, metadataProvider, sql],
  );
  const canRun = query != null && sql.trim().length > 0;
  // the error of the card's last run, as the database returned it: the card only says it failed
  const runError = useSelector((state) => {
    // the result of the card's current question only: a replaced one keeps its old result
    const dashcard = getDashCardById(state, dashcardId);
    const cardId =
      dashcard != null && isQuestionDashCard(dashcard)
        ? dashcard.card.id
        : null;
    const result =
      cardId == null ? null : getDashcardData(state, dashcardId)?.[cardId];
    const error: unknown =
      result != null && "error" in result ? result.error : null;
    return typeof error === "string" ? error : null;
  });

  const handleRun = () => {
    if (query != null && canRun) {
      dispatch(
        applySqlCard({ dashcardId, datasetQuery: Lib.toJsQuery(query) }),
      );
    }
  };

  return (
    <Box className={S.SqlEditor} data-testid="sql-query-editor">
      <Select
        aria-label={t`Database`}
        placeholder={t`Pick a database`}
        value={databaseId == null ? null : String(databaseId)}
        data={databases.map((database) => ({
          value: String(database.id),
          label: database.name,
        }))}
        onChange={(value) => setPickedDatabaseId(Number(value))}
      />
      <Box className={S.SqlCode}>
        {query != null ? (
          <CodeMirrorEditor
            query={query}
            placeholder={t`SELECT * FROM …`}
            onChange={setSql}
            onRunQuery={handleRun}
          />
        ) : (
          <Text c="text-secondary" p="md">
            {t`You can't write SQL for any database.`}
          </Text>
        )}
      </Box>
      {runError != null && (
        <Text className={S.SqlError} data-testid="sql-query-error">
          {runError}
        </Text>
      )}
      <Flex justify="flex-end" align="center">
        <Button variant="filled" disabled={!canRun} onClick={handleRun}>
          {t`Run`}
        </Button>
      </Flex>
    </Box>
  );
}
