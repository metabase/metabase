import { Fragment, type ReactNode } from "react";
import { jt, msgid, ngettext, t } from "ttag";

import { skipToken, useListDatabasesQuery } from "metabase/api";
import { Code, Flex, Stack, type StackProps } from "metabase/ui";
import {
  DataPermissionValue,
  type DatabaseId,
  type PermissionDebugAnswer,
  type PermissionDebugCollection,
  type PermissionDebugDownloads,
  type PermissionDebugImpersonation,
  type PermissionDebugReasons,
  type PermissionDebugRoute,
  type PermissionDebugSqlDownloadGroup,
  type PermissionDebugTable,
} from "metabase-types/api";

import { AttributeChip } from "../AttributeChip";
import type { PreviewTarget } from "../types";

import type { ExplainDetail } from "./ExplainAccessDetail";
import {
  BodyText,
  Row,
  SheetCard,
  SmallText,
  Status,
  StatusButton,
  ToggleRow,
  VerdictView,
} from "./ExplainAccessParts";
import {
  type DataItemType,
  type ItemAnswers,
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
  getNotFilteredStatus,
  getTableStatusDisplay,
} from "./labels";

interface ExplainAccessBodyProps {
  target: PreviewTarget;
  itemType: DataItemType;
  answers: ItemAnswers;
  /** A question's only: a dashboard's comes with its run check */
  download?: PermissionDebugAnswer;
  onOpenDetail: (detail: ExplainDetail) => void;
}

export function ExplainAccessBody({
  target,
  itemType,
  answers,
  download,
  onOpenDetail,
}: ExplainAccessBodyProps) {
  const { read, query } = answers;
  const { collection } = read.reasons;
  const tables = query.reasons.tables ?? [];

  return (
    <Stack gap="xl">
      <VerdictView verdict={getVerdict(target, answers, itemType)} />
      {collection && (
        <OpeningCard
          itemType={itemType}
          collection={collection}
          target={target}
          onOpenDetail={onOpenDetail}
        />
      )}
      {tables.length > 0 && (
        <>
          <DataCard
            itemType={itemType}
            query={query}
            onOpenDetail={onOpenDetail}
          />
          <ExploringCard
            itemType={itemType}
            tables={tables}
            onOpenDetail={onOpenDetail}
          />
          {download && (
            <DownloadCard
              tables={tables}
              download={download}
              onOpenDetail={onOpenDetail}
            />
          )}
          {query.reasons.downloads && (
            <DashboardDownloadCard
              downloads={query.reasons.downloads}
              tables={tables}
              isRefused={read.decision === "denied"}
              isUndecided={query.decision === "undecided"}
              onOpenDetail={onOpenDetail}
            />
          )}
        </>
      )}
    </Stack>
  );
}

interface OpeningCardProps {
  itemType: DataItemType | "collection";
  collection: PermissionDebugCollection;
  target: PreviewTarget;
  onOpenDetail: (detail: ExplainDetail) => void;
}

export function OpeningCard({
  itemType,
  collection,
  target,
  onOpenDetail,
}: OpeningCardProps) {
  const getDetail = () => {
    if (collection.value === "none") {
      return null;
    }
    return collection["by-rule"]
      ? t`by rule`
      : getSourceText(collection.groups);
  };
  const { title, info } = {
    question: {
      title: t`Opening this question`,
      info: t`Questions don't have their own permissions. Anyone who can see the question's collection can open the question.`,
    },
    dashboard: {
      title: t`Opening this dashboard`,
      info: t`Dashboards don't have their own permissions. Anyone who can see the dashboard's collection can open the dashboard.`,
    },
    collection: {
      title: t`Opening this collection`,
      info: t`People get the most permissive collection access across all of their groups. Dashboards and questions in this collection get the same access. Open a dashboard or question to see which tables it uses.`,
    },
  }[itemType];
  const name = getCollectionName(collection, target);

  return (
    <SheetCard
      title={title}
      info={{ label: t`About collection permissions`, text: info }}
    >
      <Row label={t`Collection`} name={name} detail={getDetail()}>
        <StatusButton
          status={getCollectionStatus(collection.value)}
          rowName={name}
          onClick={() => onOpenDetail({ kind: "collection" })}
        />
      </Row>
    </SheetCard>
  );
}

interface DataCardProps {
  itemType: DataItemType;
  query: PermissionDebugAnswer;
  onOpenDetail: (detail: ExplainDetail) => void;
}

function DataCard({ itemType, query, onOpenDetail }: DataCardProps) {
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
  const { title, info } = {
    question: {
      title: t`Data in this question`,
      info: t`View data on each table decides whether the question's results load. Row and column security shows only the rows that match the person's user attributes.`,
    },
    dashboard: {
      title: t`Data in this dashboard`,
      info: t`View data on each table decides whether the dashboard's results load. Row and column security shows only the rows that match the person's user attributes.`,
    },
  }[itemType];

  return (
    <SheetCard title={title} info={{ label: t`About View data`, text: info }}>
      <FoldedRows
        rows={blocked}
        reasons={query.reasons}
        hasChevronSlot={hasToggleRow}
        onOpenDetail={onOpenDetail}
      />
      {ruled.map(({ table, status }) => {
        const tableStatus = (
          <TableStatusButton
            table={table}
            status={status}
            onOpenDetail={onOpenDetail}
          />
        );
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
        onOpenDetail={onOpenDetail}
      />
      <FoldedRows
        rows={canView}
        reasons={query.reasons}
        hasChevronSlot={hasToggleRow}
        onOpenDetail={onOpenDetail}
      />
      {usesSql(query.reasons) && (
        <>
          {itemType === "dashboard" && (
            <SqlCards reasons={query.reasons} hasChevronSlot={hasToggleRow} />
          )}
          <BodyText c="text-secondary" py="sm">
            {t`Row and column security never applies to SQL questions.`}
          </BodyText>
        </>
      )}
    </SheetCard>
  );
}

interface SqlCardsProps {
  reasons: PermissionDebugReasons;
  hasChevronSlot: boolean;
}

/** Which of a dashboard's cards are SQL, which no row and column security rule filters */
function SqlCards({ reasons, hasChevronSlot }: SqlCardsProps) {
  const cards = reasons["sql-cards"] ?? [];
  const status = <Status status={getNotFilteredStatus()} />;

  if (cards.length === 1) {
    return (
      <Row name={cards[0].name} hasChevronSlot={hasChevronSlot}>
        {status}
      </Row>
    );
  }
  return (
    <ToggleRow name={t`${cards.length} SQL cards`} status={status}>
      {cards.map((card) => (
        <Row key={card["card-id"]} name={card.name} />
      ))}
    </ToggleRow>
  );
}

interface FoldedRowsProps {
  rows: { table: PermissionDebugTable; status: TableStatus }[];
  reasons: PermissionDebugReasons;
  hasChevronSlot: boolean;
  onOpenDetail: (detail: ExplainDetail) => void;
}

/** Tables with one status: two or more fold into a row, one stays its own */
function FoldedRows({
  rows,
  reasons,
  hasChevronSlot,
  onOpenDetail,
}: FoldedRowsProps) {
  const items = rows.map(({ table, status }) => (
    <Row
      key={table["table-id"]}
      name={table.name}
      database={table["db-name"]}
      detail={getSourceText(table["view-data"].groups)}
      note={<ConnectionNotes table={table} reasons={reasons} mt="sm" />}
      hasChevronSlot={rows.length === 1 && hasChevronSlot}
    >
      <TableStatusButton
        table={table}
        status={status}
        onOpenDetail={onOpenDetail}
      />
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

interface TableStatusButtonProps {
  table: PermissionDebugTable;
  status: TableStatus;
  onOpenDetail: (detail: ExplainDetail) => void;
}

function TableStatusButton({
  table,
  status,
  onOpenDetail,
}: TableStatusButtonProps) {
  return (
    <StatusButton
      status={getTableStatusDisplay(status)}
      rowName={table.name}
      onClick={() =>
        onOpenDetail({
          kind: "table",
          permission: "view-data",
          tableId: table["table-id"],
        })
      }
    />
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
  mt?: StackProps["mt"];
}

/** How a table's database connects for this person: routing and impersonation */
function ConnectionNotes({ table, reasons, mt }: ConnectionNotesProps) {
  const routes = (reasons.routes ?? []).filter(
    (route) => route["db-id"] === table["db-id"],
  );
  const impersonations = getImpersonations(table, reasons);

  if (routes.length === 0 && impersonations.length === 0) {
    return null;
  }

  return (
    <Stack gap="sm" mt={mt} data-testid="connection-notes">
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
    </Stack>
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

interface ExploringCardProps {
  itemType: DataItemType;
  tables: PermissionDebugTable[];
  onOpenDetail: (detail: ExplainDetail) => void;
}

function ExploringCard({ itemType, tables, onOpenDetail }: ExploringCardProps) {
  const values = new Set(tables.map((table) => table["create-queries"].value));
  const rows = tables.map((table) => (
    <Row
      key={table["table-id"]}
      name={table.name}
      database={table["db-name"]}
      detail={getSourceText(table["create-queries"].groups)}
    >
      <StatusButton
        status={getCreateQueriesStatus(table["create-queries"].value)}
        rowName={table.name}
        onClick={() =>
          onOpenDetail({
            kind: "table",
            permission: "create-queries",
            tableId: table["table-id"],
          })
        }
      />
    </Row>
  ));
  const { title, info } = {
    question: {
      title: t`Exploring this question`,
      info: t`Create queries on each table decides whether the person can explore the question's results or start a new question from those results.`,
    },
    dashboard: {
      title: t`Exploring this dashboard`,
      info: t`Create queries on each table decides whether the person can explore the dashboard's results or start a new question from those results.`,
    },
  }[itemType];

  return (
    <SheetCard
      title={title}
      info={{ label: t`About Create queries`, text: info }}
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
  onOpenDetail: (detail: ExplainDetail) => void;
}

/** What an export of the question gets, opening to what sets it */
function DownloadCard({ tables, download, onOpenDetail }: DownloadCardProps) {
  const reason = download.reasons.download;
  if (!reason) {
    return null;
  }
  const isRefused = download.decision === "denied";
  const isUndecided = download.decision === "undecided";

  return (
    <SheetCard title={t`Download`}>
      <DownloadRow
        name={reason.kind === "sql" ? t`SQL results` : t`Query builder results`}
        value={isRefused ? DataPermissionValue.NO : reason.value}
        isUndecided={isUndecided}
        isUnexplainedRefusal={
          isRefused && reason.value !== DataPermissionValue.NO
        }
      >
        {reason.kind === "sql" ? (
          <SqlDownloadRows groups={reason.groups} />
        ) : (
          <TableDownloadRows
            tables={tables}
            level={reason.value}
            onOpenDetail={onOpenDetail}
          />
        )}
      </DownloadRow>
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

interface DashboardDownloadCardProps {
  downloads: PermissionDebugDownloads;
  tables: PermissionDebugTable[];
  /** The person can't open the dashboard, so nothing on it exports */
  isRefused: boolean;
  /** Run can't tell whether the person sees the dashboard's results */
  isUndecided: boolean;
  onOpenDetail: (detail: ExplainDetail) => void;
}

/** What exports of a dashboard's questions get, under the query builder's rule and the SQL one */
function DashboardDownloadCard({
  downloads: { cards, databases },
  tables,
  isRefused,
  isUndecided,
  onOpenDetail,
}: DashboardDownloadCardProps) {
  const getTableDatabaseName = (databaseId: DatabaseId) =>
    tables.find((table) => table["db-id"] === databaseId)?.["db-name"];
  const hasUnnamedDatabase =
    databases.length > 1 &&
    databases.some(
      (database) => getTableDatabaseName(database["db-id"]) == null,
    );
  const { data: databaseList } = useListDatabasesQuery(
    hasUnnamedDatabase ? undefined : skipToken,
  );
  const getDatabaseName = (databaseId: DatabaseId) =>
    getTableDatabaseName(databaseId) ??
    databaseList?.data.find((database) => database.id === databaseId)?.name ??
    "";

  if (cards.length === 0 && databases.length === 0) {
    return null;
  }
  const getKindValue = (items: { value: string }[]) => {
    if (isRefused) {
      return DataPermissionValue.NO;
    }
    const values = new Set(items.map((item) => item.value));
    return values.size === 1 ? items[0].value : null;
  };
  const isRefusedAbove = (items: { value: string }[]) =>
    isRefused && items.some((item) => item.value !== DataPermissionValue.NO);
  // A level of No alone still refuses, whatever Run answers
  const isKindUndecided = (items: { value: string }[]) =>
    isUndecided && getKindValue(items) !== DataPermissionValue.NO;
  const hasUndecidedKind =
    (cards.length > 0 && isKindUndecided(cards)) ||
    (databases.length > 0 && isKindUndecided(databases));
  const sqlCount = databases.reduce(
    (count, database) => count + database.cards,
    0,
  );
  const [onlyDatabase] = databases;

  return (
    <SheetCard title={t`Download`}>
      {cards.length > 0 && (
        <DownloadRow
          name={t`Query builder results · ${cards.length}`}
          value={getKindValue(cards)}
          variesLabel={t`Varies by question`}
          isUndecided={isKindUndecided(cards)}
          isUnexplainedRefusal={isRefusedAbove(cards)}
        >
          {cards.map((card) => (
            <CardDownloadRow
              key={card["card-id"]}
              card={card}
              tables={tables.filter((table) =>
                card["table-ids"].includes(table["table-id"]),
              )}
              onOpenDetail={onOpenDetail}
            />
          ))}
        </DownloadRow>
      )}
      {databases.length === 1 && (
        <DownloadRow
          name={t`SQL results · ${sqlCount}`}
          value={getKindValue(databases)}
          isUndecided={isKindUndecided(databases)}
          isUnexplainedRefusal={isAboveEveryGroup(
            getKindValue(databases),
            onlyDatabase.groups,
          )}
        >
          <SqlDownloadRows groups={onlyDatabase.groups} />
        </DownloadRow>
      )}
      {databases.length > 1 && (
        <DownloadRow
          name={t`SQL results · ${sqlCount}`}
          value={getKindValue(databases)}
          variesLabel={t`Varies by database`}
          isUndecided={isKindUndecided(databases)}
          isUnexplainedRefusal={isRefusedAbove(databases)}
        >
          {databases.map((database) => {
            const name = getDatabaseName(database["db-id"]);

            return (
              <DownloadRow
                key={database["db-id"]}
                name={database.cards > 1 ? `${name} · ${database.cards}` : name}
                value={database.value}
                isUnexplainedRefusal={isAboveEveryGroup(
                  database.value,
                  database.groups,
                )}
              >
                <SqlDownloadRows groups={database.groups} />
              </DownloadRow>
            );
          })}
        </DownloadRow>
      )}
      {hasUndecidedKind && <UndecidedDownloadNote />}
    </SheetCard>
  );
}

/** Whether the value is "no" although at least one group's own level allows downloads */
function isAboveEveryGroup(
  value: string | null,
  groups: PermissionDebugSqlDownloadGroup[],
) {
  return (
    value === DataPermissionValue.NO &&
    groups.some((group) => group.value !== DataPermissionValue.NO)
  );
}

interface CardDownloadRowProps {
  card: PermissionDebugDownloads["cards"][number];
  /** The tables the card reads */
  tables: PermissionDebugTable[];
  onOpenDetail: (detail: ExplainDetail) => void;
}

function CardDownloadRow({ card, tables, onOpenDetail }: CardDownloadRowProps) {
  const hasBarringTable = tables.some(
    (table) => table["download-results"].value === DataPermissionValue.NO,
  );

  return (
    <DownloadRow
      name={card.name}
      value={card.value}
      isUnexplainedRefusal={
        card.value === DataPermissionValue.NO && !hasBarringTable
      }
    >
      <TableDownloadRows
        tables={tables}
        level={card.value}
        onOpenDetail={onOpenDetail}
      />
    </DownloadRow>
  );
}

interface DownloadRowProps {
  name: string;
  /** What an export gets, `null` when the rows inside differ */
  value: string | null;
  /** What a row without one value reads */
  variesLabel?: string;
  /** The export's answer depends on Run, which can't tell */
  isUndecided?: boolean;
  /** Nothing can be exported and no row inside shows why */
  isUnexplainedRefusal: boolean;
  children: ReactNode;
}

function DownloadRow({
  name,
  value,
  variesLabel,
  isUndecided,
  isUnexplainedRefusal,
  children,
}: DownloadRowProps) {
  return (
    <ToggleRow
      name={name}
      status={
        isUndecided ? (
          <Status status={getCannotTellStatus()} />
        ) : value === null ? (
          <BodyText c="text-secondary" flex="none">
            {variesLabel}
          </BodyText>
        ) : (
          <Status status={getDownloadStatus(value)} />
        )
      }
    >
      {isUnexplainedRefusal && (
        <BodyText py="sm">{t`They can't download these results.`}</BodyText>
      )}
      {children}
    </ToggleRow>
  );
}

interface TableDownloadRowsProps {
  tables: PermissionDebugTable[];
  /** What the question's export gets */
  level: string;
  onOpenDetail: (detail: ExplainDetail) => void;
}

function TableDownloadRows({
  tables,
  level,
  onOpenDetail,
}: TableDownloadRowsProps) {
  return (
    <>
      <BodyText c="text-secondary" py="sm">
        {t`The question gets the lowest level among the tables it reads. Each table's level is the best that any of the person's groups gives it.`}
      </BodyText>
      {tables.map((table) => {
        const { value, groups } = table["download-results"];
        const detail = [
          value === DataPermissionValue.NO
            ? t`from every group`
            : getSourceText(groups),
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
            <StatusButton
              status={getDownloadResultsStatus(value)}
              rowName={table.name}
              onClick={() =>
                onOpenDetail({
                  kind: "table",
                  permission: "download-results",
                  tableId: table["table-id"],
                })
              }
            />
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
