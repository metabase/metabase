import { Fragment } from "react";
import { jt, msgid, ngettext, t } from "ttag";

import { Code, Flex, Stack } from "metabase/ui";
import type {
  PermissionDebugAnswer,
  PermissionDebugCollection,
  PermissionDebugImpersonation,
  PermissionDebugReasons,
  PermissionDebugRoute,
  PermissionDebugSqlDownloadGroup,
  PermissionDebugTable,
} from "metabase-types/api";

import { AttributeChip } from "../AttributeChip";
import type { PreviewTarget } from "../types";

import {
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
  getSqlGroupReason,
  getTablesWithStatus,
  getVerdict,
  setsDownloadLimit,
  usesSql,
} from "./explain";
import {
  getCannotTellStatus,
  getCollectionStatus,
  getCreateQueriesStatus,
  getDownloadResultsStatus,
  getDownloadStatus,
  getTableStatusDisplay,
} from "./labels";

interface ExplainAccessBodyProps {
  target: PreviewTarget;
  answers: QuestionAnswers;
  download: PermissionDebugAnswer;
}

export function ExplainAccessBody({
  target,
  answers,
  download,
}: ExplainAccessBodyProps) {
  const { read, query } = answers;
  const { collection } = read.reasons;
  const tables = query.reasons.tables ?? [];

  return (
    <Stack gap="xl">
      <VerdictView verdict={getVerdict(target, answers)} />
      {collection && <OpeningCard collection={collection} target={target} />}
      {tables.length > 0 && (
        <>
          <DataCard query={query} />
          <ExploringCard tables={tables} />
          <DownloadCard tables={tables} download={download} />
        </>
      )}
    </Stack>
  );
}

interface OpeningCardProps {
  collection: PermissionDebugCollection;
  target: PreviewTarget;
}

function OpeningCard({ collection, target }: OpeningCardProps) {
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
        name={getCollectionName(collection, target)}
        detail={getDetail()}
      >
        <Status status={getCollectionStatus(collection.value)} />
      </Row>
    </SheetCard>
  );
}

function DataCard({ query }: { query: PermissionDebugAnswer }) {
  const rows = getTablesWithStatus(query);
  const ofStatus = (wanted: TableStatus) =>
    rows.filter(({ status }) => status === wanted);
  const blocked = ofStatus("blocked");
  const ruled = [...ofStatus("sandboxed"), ...ofStatus("impersonated")];
  const noSelfService = ofStatus("no-self-service");
  const canView = ofStatus("can-view");
  const isLoneTable = rows.length === 1;
  const hasToggleRow =
    (ruled.length > 0 && !isLoneTable) ||
    [blocked, noSelfService, canView].some((fold) => fold.length > 1);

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
      {ruled.map(({ table, status }) => {
        const tableStatus = <Status status={getTableStatusDisplay(status)} />;
        const rules = <TableRules table={table} reasons={query.reasons} />;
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
        rows={noSelfService}
        reasons={query.reasons}
        hasChevronSlot={hasToggleRow}
      />
      <FoldedRows
        rows={canView}
        reasons={query.reasons}
        hasChevronSlot={hasToggleRow}
      />
      {usesSql(query.reasons) && (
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
      name={ngettext(
        msgid`${rows.length} table`,
        `${rows.length} tables`,
        rows.length,
      )}
      summary={<Status status={getTableStatusDisplay(rows[0].status)} />}
    >
      {items}
    </ToggleRow>
  );
}

interface TableRulesProps {
  table: PermissionDebugTable;
  reasons: PermissionDebugReasons;
}

/** What limits a table: how it connects, one line per attribute, and who set the rule */
function TableRules({ table, reasons }: TableRulesProps) {
  const sandboxes = getEnforcedSandboxes(table);
  const rules = [...sandboxes, ...getImpersonations(table, reasons)];
  const groups = [...new Set(rules.map((rule) => rule["group-name"]))];

  return (
    <Stack gap="sm" pb="sm">
      <ConnectionNotes table={table} reasons={reasons} />
      {sandboxes.flatMap((sandbox) =>
        sandbox.filters.map((filter) => (
          <Flex
            key={`${sandbox["sandbox-id"]}-${filter.attribute}`}
            align="center"
            gap="sm"
            wrap="wrap"
          >
            <AttributeChip
              name={filter.attribute}
              value={filter.value || null}
            />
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
  const impersonations = getImpersonations(table, reasons);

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
    case "no-destination":
      return jt`Database routing: ${(
        <AttributeChip
          key="attribute"
          name={route.attribute}
          value={route.value || null}
        />
      )}`;
  }
}

interface ImpersonationSentenceProps {
  impersonation: PermissionDebugImpersonation;
}

function ImpersonationSentence({ impersonation }: ImpersonationSentenceProps) {
  // Without a value there is no role to name
  if (!impersonation.value?.trim()) {
    return jt`Impersonation: ${(
      <AttributeChip
        key="attribute"
        name={impersonation.attribute}
        value={null}
      />
    )}`;
  }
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
          name={ngettext(
            msgid`${tables.length} table`,
            `${tables.length} tables`,
            tables.length,
          )}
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

/** What an export of the question gets, opening to what sets it */
function DownloadCard({ tables, download }: DownloadCardProps) {
  const reason = download.reasons.download;
  if (!reason) {
    return null;
  }
  const isRefused = download.decision === "denied";
  const isUndecided = download.decision === "undecided";

  return (
    <SheetCard title={t`Download`}>
      <ToggleRow
        name={reason.kind === "sql" ? t`SQL results` : t`Query builder results`}
        status={
          <Status
            status={
              isUndecided
                ? getCannotTellStatus()
                : getDownloadStatus(isRefused ? "no" : reason.value)
            }
          />
        }
      >
        {/* A level above none says nothing about why the export is refused */}
        {isRefused && reason.value !== "no" && (
          <BodyText py="sm">{t`They can't download these results.`}</BodyText>
        )}
        {reason.kind === "sql" ? (
          <SqlDownloadRows groups={reason.groups} />
        ) : (
          <TableDownloadRows tables={tables} level={reason.value} />
        )}
      </ToggleRow>
      {isUndecided && <UndecidedDownloadNote />}
    </SheetCard>
  );
}

function UndecidedDownloadNote() {
  return (
    <BodyText c="text-secondary" py="sm">
      {t`Download access depends on whether they can see the results.`}
    </BodyText>
  );
}

interface TableDownloadRowsProps {
  tables: PermissionDebugTable[];
  /** What the question's export gets */
  level: string;
}

function TableDownloadRows({ tables, level }: TableDownloadRowsProps) {
  return (
    <>
      <BodyText c="text-secondary" py="sm">
        {t`The question gets the lowest level among the tables it reads. Each table's level is the best that any of the person's groups gives it.`}
      </BodyText>
      {tables.map((table) => {
        const { value, groups } = table["download-results"];
        const detail = [
          value === "no" ? t`from every group` : getSourceText(groups),
          setsDownloadLimit(table, tables, level) ? t`sets the limit` : null,
        ]
          .filter(Boolean)
          .join(" · ");

        return (
          <Row
            key={table["table-id"]}
            name={table.name}
            database={table["db-name"]}
            detail={detail}
          >
            <Status status={getDownloadResultsStatus(value)} />
          </Row>
        );
      })}
    </>
  );
}

function SqlDownloadRows({
  groups,
}: {
  groups: PermissionDebugSqlDownloadGroup[];
}) {
  return (
    <>
      <BodyText c="text-secondary" py="sm">
        {t`Each group gets its lowest level on any table in the database. The best group's level applies.`}
      </BodyText>
      {groups.map((group) => (
        <Row
          key={group["group-id"]}
          name={group["group-name"]}
          detail={getSqlGroupReason(group)}
        >
          <Status status={getDownloadResultsStatus(group.value)} />
        </Row>
      ))}
    </>
  );
}
