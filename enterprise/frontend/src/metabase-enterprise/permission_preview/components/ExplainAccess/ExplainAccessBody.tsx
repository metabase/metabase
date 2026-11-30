import { Fragment } from "react";
import { jt, t } from "ttag";

import { Code, Flex, Stack } from "metabase/ui";
import type {
  PermissionDebugAnswer,
  PermissionDebugCollection,
  PermissionDebugDecision,
  PermissionDebugImpersonation,
  PermissionDebugReasons,
  PermissionDebugRoute,
  PermissionDebugTable,
} from "metabase-types/api";

import {
  AttributeTag,
  BodyText,
  Row,
  SheetCard,
  SmallText,
  Status,
  ToggleRow,
  VerdictView,
} from "./ExplainAccessParts";
import {
  type QuestionAnswers,
  type TableStatus,
  getCollectionName,
  getEnforcedSandboxes,
  getImpersonations,
  getSourceText,
  getTableProblemNotes,
  getTablesWithStatus,
  getVerdict,
  shouldWarnAboutSql,
} from "./explain";
import {
  getCollectionStatus,
  getCreateQueriesStatus,
  getDownloadStatus,
  getTableStatusDisplay,
} from "./labels";

interface ExplainAccessBodyProps {
  userName: string;
  answers: QuestionAnswers;
  download: PermissionDebugAnswer;
}

export function ExplainAccessBody({
  userName,
  answers,
  download,
}: ExplainAccessBodyProps) {
  const { read, query } = answers;
  const { collection } = read.reasons;
  const tables = query.reasons.tables ?? [];

  return (
    <Stack gap="xl">
      <VerdictView verdict={getVerdict(userName, answers)} />
      {collection && (
        <OpeningCard collection={collection} userName={userName} />
      )}
      {tables.length > 0 && (
        <>
          <DataCard query={query} userName={userName} />
          <ExploringCard tables={tables} />
          <DownloadCard tables={tables} download={download} />
        </>
      )}
    </Stack>
  );
}

interface OpeningCardProps {
  collection: PermissionDebugCollection;
  userName: string;
}

function OpeningCard({ collection, userName }: OpeningCardProps) {
  const getDetail = () => {
    if (collection.value === "none") {
      return null;
    }
    return collection["by-rule"]
      ? t`by rule`
      : getSourceText(collection.groups);
  };

  return (
    <SheetCard
      title={t`Opening this question`}
      info={{
        label: t`About collection permissions`,
        text: t`Questions don't have their own permissions. Anyone who can see the question's collection can open the question.`,
      }}
    >
      <Row
        label={t`Collection`}
        name={getCollectionName(collection, userName)}
        detail={getDetail()}
      >
        <Status status={getCollectionStatus(collection.value)} />
      </Row>
    </SheetCard>
  );
}

interface DataCardProps {
  query: PermissionDebugAnswer;
  userName: string;
}

function DataCard({ query, userName }: DataCardProps) {
  const rows = getTablesWithStatus(query);
  const ofStatus = (...statuses: TableStatus[]) =>
    rows.filter(({ status }) => statuses.includes(status));
  const blocked = ofStatus("blocked");
  const limited = ofStatus("cant-load", "filtered");
  const fullAccess = ofStatus("full-access");
  const isLoneTable = rows.length === 1;
  const hasToggleRow =
    (limited.length > 0 && !isLoneTable) ||
    blocked.length > 1 ||
    fullAccess.length > 1;

  return (
    <SheetCard
      title={t`Data in this question`}
      info={{
        label: t`About View data`,
        text: t`View data on each table decides whether the question's results load. Row and column security shows only the rows that match the person's user attributes.`,
      }}
    >
      <FoldedRows
        rows={blocked}
        reasons={query.reasons}
        hasChevronSlot={hasToggleRow}
      />
      {limited.map(({ table, status }) => {
        const tableStatus = <Status status={getTableStatusDisplay(status)} />;
        const rules = (
          <TableRules
            table={table}
            reasons={query.reasons}
            userName={userName}
          />
        );
        // A lone table has nothing to fold away from, so its rules stay shown
        return isLoneTable ? (
          <Fragment key={table["table-id"]}>
            <Row name={table.name} database={table["db-name"]}>
              {tableStatus}
            </Row>
            {rules}
          </Fragment>
        ) : (
          <ToggleRow
            key={table["table-id"]}
            name={table.name}
            database={table["db-name"]}
            status={tableStatus}
            initiallyOpen
          >
            {rules}
          </ToggleRow>
        );
      })}
      <FoldedRows
        rows={fullAccess}
        reasons={query.reasons}
        hasChevronSlot={hasToggleRow}
      />
      {shouldWarnAboutSql(query.reasons) && (
        <BodyText c="text-secondary" py="sm">
          {t`Row and column security never applies to SQL questions.`}
        </BodyText>
      )}
    </SheetCard>
  );
}

interface FoldedRowsProps {
  rows: { table: PermissionDebugTable; status: TableStatus }[];
  reasons: PermissionDebugReasons;
  hasChevronSlot: boolean;
}

/** Tables with one status: two or more fold into a row, one stays its own */
function FoldedRows({ rows, reasons, hasChevronSlot }: FoldedRowsProps) {
  const items = rows.map(({ table, status }) => (
    <Row
      key={table["table-id"]}
      name={table.name}
      database={table["db-name"]}
      detail={getSourceText(table["view-data"].groups)}
      note={<ConnectionNotes table={table} reasons={reasons} />}
      hasChevronSlot={rows.length === 1 && hasChevronSlot}
    >
      <Status status={getTableStatusDisplay(status)} />
    </Row>
  ));

  if (rows.length < 2) {
    return items;
  }
  return (
    <ToggleRow
      name={t`${rows.length} tables`}
      summary={<Status status={getTableStatusDisplay(rows[0].status)} />}
    >
      {items}
    </ToggleRow>
  );
}

interface TableRulesProps {
  table: PermissionDebugTable;
  reasons: PermissionDebugReasons;
  userName: string;
}

/** What limits a table: why it fails, one line per attribute, and who set the rule */
function TableRules({ table, reasons, userName }: TableRulesProps) {
  const sandboxes = getEnforcedSandboxes(table);
  const groups = [
    ...new Set(sandboxes.map((sandbox) => sandbox["group-name"])),
  ];

  return (
    <Stack gap="sm" pb="sm">
      <ConnectionNotes table={table} reasons={reasons} />
      {getTableProblemNotes(table, reasons, userName).map((note) => (
        <BodyText key={note}>{note}</BodyText>
      ))}
      {sandboxes.flatMap((sandbox) =>
        sandbox.filters.map((filter) => (
          <Flex
            key={`${sandbox["sandbox-id"]}-${filter.attribute}`}
            align="center"
            gap="sm"
            wrap="wrap"
          >
            <AttributeTag name={filter.attribute} value={filter.value} />
            <SmallText>{`→ ${filter.column}`}</SmallText>
          </Flex>
        )),
      )}
      {groups.length > 0 && (
        <SmallText>{t`Rules set by ${groups.join(", ")}`}</SmallText>
      )}
    </Stack>
  );
}

interface ConnectionNotesProps {
  table: PermissionDebugTable;
  reasons: PermissionDebugReasons;
}

/** How a table's database connects for this person: routing and impersonation */
function ConnectionNotes({ table, reasons }: ConnectionNotesProps) {
  const routes = (reasons.routes ?? []).filter(
    (route) => route["db-id"] === table["db-id"],
  );
  // A role without a value, or on a database with a problem, connects nowhere, and the table's problem says why
  const hasDatabaseProblem = (reasons.problems ?? []).some(
    (problem) => "db-id" in problem && problem["db-id"] === table["db-id"],
  );
  const impersonations = getImpersonations(table, reasons).filter(
    (impersonation) => !impersonation["missing?"] && !hasDatabaseProblem,
  );

  return (
    <>
      {routes.map((route) => (
        <BodyText key={`route-${route["db-id"]}`}>
          <RouteSentence route={route} />
        </BodyText>
      ))}
      {impersonations.map((impersonation) => (
        <BodyText key={`impersonation-${impersonation["group-id"]}`}>
          <ImpersonationSentence impersonation={impersonation} />
        </BodyText>
      ))}
    </>
  );
}

/** Values from the data go in code, so fixed text and values stay apart */
function RouteSentence({ route }: { route: PermissionDebugRoute }) {
  const attribute = <Code key="attribute">{route.attribute}</Code>;
  const value = <Code key="value">{route.value}</Code>;
  const destination = (
    <Code key="destination">{route["destination-name"]}</Code>
  );

  switch (route.status) {
    case "routed":
      return jt`Database routing: queries go to ${destination}, picked by ${attribute} = ${value}.`;
    case "router":
      return jt`Database routing: queries stay on this database (${attribute} = ${value}).`;
    case "missing-value":
      return jt`Database routing: every query fails, because there is no value for ${attribute}.`;
    case "no-destination":
      return jt`Database routing: every query fails, because no database is named ${value}.`;
  }
}

interface ImpersonationSentenceProps {
  impersonation: PermissionDebugImpersonation;
}

function ImpersonationSentence({ impersonation }: ImpersonationSentenceProps) {
  const attribute = <Code key="attribute">{impersonation.attribute}</Code>;
  const role = <Code key="role">{impersonation.value}</Code>;
  return jt`Impersonation: connects as the role ${role}, set by ${attribute}.`;
}

function ExploringCard({ tables }: { tables: PermissionDebugTable[] }) {
  const values = new Set(tables.map((table) => table["create-queries"].value));
  const rows = tables.map((table) => (
    <Row
      key={table["table-id"]}
      name={table.name}
      database={table["db-name"]}
      detail={getSourceText(table["create-queries"].groups)}
    >
      <Status status={getCreateQueriesStatus(table["create-queries"].value)} />
    </Row>
  ));

  return (
    <SheetCard
      title={t`Exploring this question`}
      info={{
        label: t`About Create queries`,
        text: t`Create queries on each table decides whether the person can explore the question's results or start a new question from those results.`,
      }}
    >
      {tables.length === 1 ? (
        rows
      ) : (
        <ToggleRow
          name={t`${tables.length} tables`}
          summary={
            values.size === 1 ? (
              <Status
                status={getCreateQueriesStatus(
                  tables[0]["create-queries"].value,
                )}
              />
            ) : (
              <BodyText c="text-secondary" flex="none">
                {t`Varies by table`}
              </BodyText>
            )
          }
        >
          {rows}
        </ToggleRow>
      )}
    </SheetCard>
  );
}

interface DownloadCardProps {
  tables: PermissionDebugTable[];
  download: PermissionDebugAnswer;
}

/** The download level that says what the whole question's download comes to */
const DOWNLOAD_VALUES: Record<PermissionDebugDecision, string> = {
  allow: "one-million-rows",
  limited: "ten-thousand-rows",
  denied: "no",
};

function DownloadCard({ tables, download }: DownloadCardProps) {
  const sentences: Record<PermissionDebugDecision, string> = {
    allow: t`They can download the full result.`,
    limited: t`Their downloads are capped below the full result.`,
    denied: t`They can't download these results.`,
  };

  return (
    <SheetCard>
      <ToggleRow
        name={t`Download`}
        summary={
          <Status
            status={getDownloadStatus(DOWNLOAD_VALUES[download.decision])}
          />
        }
      >
        <BodyText py="sm">{sentences[download.decision]}</BodyText>
        {tables.map((table) => (
          <Row
            key={table["table-id"]}
            name={table.name}
            database={table["db-name"]}
          >
            <Status
              status={getDownloadStatus(table["download-results"].value)}
            />
          </Row>
        ))}
      </ToggleRow>
    </SheetCard>
  );
}
