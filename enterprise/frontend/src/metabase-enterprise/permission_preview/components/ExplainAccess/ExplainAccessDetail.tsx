import type { ReactNode } from "react";
import { t } from "ttag";

import { Badge, Box, Flex, Icon, Stack } from "metabase/ui";
import {
  DataPermissionValue,
  type PermissionDebugCollection,
  type PermissionDebugGroupValue,
  type PermissionDebugImpersonation,
  type PermissionDebugReasons,
  type PermissionDebugSandbox,
  type PermissionDebugTable,
  type TableId,
} from "metabase-types/api";

import { AttributeChip } from "../AttributeChip";
import type { PreviewTarget } from "../types";

import { BodyText, SheetCard, SmallText, Status } from "./ExplainAccessParts";
import {
  getEnforcedSandboxes,
  getImpersonations,
  getSourceGroupNames,
  getTableStatus,
} from "./explain";
import {
  type ValueStatus,
  getCollectionStatus,
  getCreateQueriesStatus,
  getDownloadResultsStatus,
  getTableStatusDisplay,
  getViewDataStatus,
} from "./labels";

type TablePermissionName = "view-data" | "create-queries" | "download-results";

/** The status whose reason is open */
export type ExplainDetail =
  | { kind: "collection" }
  | { kind: "table"; permission: TablePermissionName; tableId: TableId };

interface CollectionDetailProps {
  target: PreviewTarget;
  collection: PermissionDebugCollection;
}

export function CollectionDetail({
  target,
  collection,
}: CollectionDetailProps) {
  const status = getCollectionStatus(collection.value);
  const applying = collection.groups.filter((group) => group["applies?"]);

  const getSentence = () => {
    const { value } = collection;
    if (value === "none") {
      return target.kind === "group"
        ? t`A member of ${target.group.name} can't open ${collection.name}.`
        : t`${target.user.common_name} can't open ${collection.name}.`;
    }
    if (collection["by-rule"]) {
      return getCollectionRuleSentence(target, collection, value);
    }
    const groupNames = isSameForAll(collection.groups)
      ? null
      : getSourceGroupNames(applying);
    return getCollectionAccessSentence(
      target,
      collection.name,
      value,
      groupNames,
    );
  };

  return (
    <Stack gap="xl">
      <ResultCard status={status}>{getSentence()}</ResultCard>
      {!collection["by-rule"] && collection.groups.length > 0 && (
        <GroupsCard
          groups={collection.groups}
          getStatus={getCollectionStatus}
          conclusion={
            isSameForAll(collection.groups)
              ? getCollectionEveryGroupSentence(target, collection.value)
              : t`The most permissive group applies.`
          }
        />
      )}
    </Stack>
  );
}

type CollectionAccess = "curate" | "view";

// Whole sentences per kind of person: a translator can't fit a name phrase into a shared one
function getCollectionRuleSentence(
  target: PreviewTarget,
  collection: PermissionDebugCollection,
  value: CollectionAccess,
) {
  const name = collection.name;
  if (target.kind === "group") {
    const group = target.group.name;
    switch (value) {
      case "curate":
        return t`A member of ${group} has Curate access to ${name}, by rule.`;
      case "view":
        return t`A member of ${group} has View access to ${name}, by rule.`;
    }
  }
  const userName = target.user.common_name;
  // Only their own personal collection is theirs by rule
  if (collection["personal?"]) {
    switch (value) {
      case "curate":
        return t`${userName} has Curate access to ${userName}'s personal collection, by rule.`;
      case "view":
        return t`${userName} has View access to ${userName}'s personal collection, by rule.`;
    }
  }
  switch (value) {
    case "curate":
      return t`${userName} has Curate access to ${name}, by rule.`;
    case "view":
      return t`${userName} has View access to ${name}, by rule.`;
  }
}

function getCollectionAccessSentence(
  target: PreviewTarget,
  name: string,
  value: CollectionAccess,
  groupNames: string | null,
) {
  if (target.kind === "group") {
    const group = target.group.name;
    switch (value) {
      case "curate":
        return groupNames
          ? t`A member of ${group} has Curate access to ${name}, from ${groupNames}.`
          : t`A member of ${group} has Curate access to ${name}.`;
      case "view":
        return groupNames
          ? t`A member of ${group} has View access to ${name}, from ${groupNames}.`
          : t`A member of ${group} has View access to ${name}.`;
    }
  }
  const userName = target.user.common_name;
  switch (value) {
    case "curate":
      return groupNames
        ? t`${userName} has Curate access to ${name}, from ${groupNames}.`
        : t`${userName} has Curate access to ${name}.`;
    case "view":
      return groupNames
        ? t`${userName} has View access to ${name}, from ${groupNames}.`
        : t`${userName} has View access to ${name}.`;
  }
}

function getCollectionEveryGroupSentence(
  target: PreviewTarget,
  value: PermissionDebugCollection["value"],
) {
  if (target.kind === "group") {
    const group = target.group.name;
    switch (value) {
      case "curate":
        return t`A member of ${group} has collection access set to Curate in every group they're in.`;
      case "view":
        return t`A member of ${group} has collection access set to View in every group they're in.`;
      case "none":
        return t`A member of ${group} has collection access set to No access in every group they're in.`;
    }
  }
  const userName = target.user.common_name;
  switch (value) {
    case "curate":
      return t`${userName} has collection access set to Curate in every group they're in.`;
    case "view":
      return t`${userName} has collection access set to View in every group they're in.`;
    case "none":
      return t`${userName} has collection access set to No access in every group they're in.`;
  }
}

interface TableDetailProps {
  target: PreviewTarget;
  permission: TablePermissionName;
  table: PermissionDebugTable;
  reasons: PermissionDebugReasons;
}

export function TableDetail({
  target,
  permission,
  table,
  reasons,
}: TableDetailProps) {
  const isViewData = permission === "view-data";
  const isBlocked =
    isViewData && table["view-data"].value === DataPermissionValue.BLOCKED;
  const sandboxes = isViewData && !isBlocked ? getEnforcedSandboxes(table) : [];
  const impersonations =
    isViewData && !isBlocked ? getImpersonations(table, reasons) : [];

  return (
    <Stack gap="xl">
      <TableResult
        target={target}
        permission={permission}
        table={table}
        reasons={reasons}
        sandboxes={sandboxes}
        impersonations={impersonations}
      />
      {sandboxes.map((sandbox) => (
        <SandboxCard key={sandbox["sandbox-id"]} sandbox={sandbox} />
      ))}
      {impersonations.map((impersonation) => (
        <ImpersonationCard
          key={impersonation["group-id"]}
          impersonation={impersonation}
        />
      ))}
      <TableGroups target={target} permission={permission} table={table} />
    </Stack>
  );
}

const PERMISSION_STATUSES: Record<
  TablePermissionName,
  (value: string) => ValueStatus
> = {
  "view-data": getViewDataStatus,
  "create-queries": getCreateQueriesStatus,
  "download-results": getDownloadResultsStatus,
};

interface TableResultProps extends TableDetailProps {
  sandboxes: PermissionDebugSandbox[];
  impersonations: PermissionDebugImpersonation[];
}

function TableResult({
  target,
  permission,
  table,
  reasons,
  sandboxes,
  impersonations,
}: TableResultProps) {
  const { value, groups } = table[permission];
  const tableName = table.name;
  const database = table["db-name"];
  const isBlocked =
    permission === "view-data" && value === DataPermissionValue.BLOCKED;
  const status =
    permission === "view-data"
      ? getTableStatusDisplay(getTableStatus(table, { reasons }))
      : PERMISSION_STATUSES[permission](value);

  const getSentences = () => {
    const sentences = getTableLimitSentences(target, tableName, database);
    if (isBlocked) {
      return [sentences.blocked];
    }
    const limits = [
      ...sandboxes.map((sandbox) =>
        sandbox["columns-limited?"] ? sentences.rowsAndColumns : sentences.rows,
      ),
      ...(impersonations.length > 0 ? [sentences.role] : []),
    ];
    if (limits.length > 0) {
      return limits;
    }
    if (permission === "create-queries") {
      return [
        getExploreSentence(
          target,
          tableName,
          value,
          getSourceGroupNames(groups),
        ),
      ];
    }
    const groupNames = isSameForAll(groups)
      ? null
      : getSourceGroupNames(groups);
    return [
      permission === "view-data"
        ? getViewDataSentence(target, tableName, value, groupNames)
        : getDownloadResultsSentence(target, tableName, value, groupNames),
    ];
  };

  return (
    <ResultCard status={status}>
      {[...new Set(getSentences())].join(" ")}
    </ResultCard>
  );
}

function getTableLimitSentences(
  target: PreviewTarget,
  tableName: string,
  database: string,
) {
  if (target.kind === "group") {
    const group = target.group.name;
    return {
      blocked: t`A member of ${group} is blocked from ${database} / ${tableName}.`,
      rowsAndColumns: t`A member of ${group} sees only the ${tableName} rows and columns that the saved question below returns.`,
      rows: t`A member of ${group} sees only the ${tableName} rows that match the user attributes below.`,
      role: t`A member of ${group} queries ${database} with the database role below.`,
    };
  }
  const userName = target.user.common_name;
  return {
    blocked: t`${userName} is blocked from ${database} / ${tableName}.`,
    rowsAndColumns: t`${userName} sees only the ${tableName} rows and columns that the saved question below returns.`,
    rows: t`${userName} sees only the ${tableName} rows that match the user attributes below.`,
    role: t`${userName} queries ${database} with the database role below.`,
  };
}

/** View data other than blocked, which has its own sentence */
function getViewDataSentence(
  target: PreviewTarget,
  tableName: string,
  value: string,
  groupNames: string | null,
) {
  const isLegacy = value === DataPermissionValue.LEGACY_NO_SELF_SERVICE;
  if (target.kind === "group") {
    const group = target.group.name;
    if (isLegacy) {
      return groupNames
        ? t`A member of ${group} has View data set to No self-service (Deprecated) on ${tableName}, from ${groupNames}.`
        : t`A member of ${group} has View data set to No self-service (Deprecated) on ${tableName}.`;
    }
    return groupNames
      ? t`A member of ${group} has View data set to Can view on ${tableName}, from ${groupNames}.`
      : t`A member of ${group} has View data set to Can view on ${tableName}.`;
  }
  const userName = target.user.common_name;
  if (isLegacy) {
    return groupNames
      ? t`${userName} has View data set to No self-service (Deprecated) on ${tableName}, from ${groupNames}.`
      : t`${userName} has View data set to No self-service (Deprecated) on ${tableName}.`;
  }
  return groupNames
    ? t`${userName} has View data set to Can view on ${tableName}, from ${groupNames}.`
    : t`${userName} has View data set to Can view on ${tableName}.`;
}

function getDownloadResultsSentence(
  target: PreviewTarget,
  tableName: string,
  value: string,
  groupNames: string | null,
) {
  if (target.kind === "group") {
    const group = target.group.name;
    switch (value) {
      case "one-million-rows":
        return groupNames
          ? t`A member of ${group} has Download results set to 1 million rows on ${tableName}, from ${groupNames}.`
          : t`A member of ${group} has Download results set to 1 million rows on ${tableName}.`;
      case "ten-thousand-rows":
        return groupNames
          ? t`A member of ${group} has Download results set to 10 thousand rows on ${tableName}, from ${groupNames}.`
          : t`A member of ${group} has Download results set to 10 thousand rows on ${tableName}.`;
      default:
        return groupNames
          ? t`A member of ${group} has Download results set to No on ${tableName}, from ${groupNames}.`
          : t`A member of ${group} has Download results set to No on ${tableName}.`;
    }
  }
  const userName = target.user.common_name;
  switch (value) {
    case "one-million-rows":
      return groupNames
        ? t`${userName} has Download results set to 1 million rows on ${tableName}, from ${groupNames}.`
        : t`${userName} has Download results set to 1 million rows on ${tableName}.`;
    case "ten-thousand-rows":
      return groupNames
        ? t`${userName} has Download results set to 10 thousand rows on ${tableName}, from ${groupNames}.`
        : t`${userName} has Download results set to 10 thousand rows on ${tableName}.`;
    default:
      return groupNames
        ? t`${userName} has Download results set to No on ${tableName}, from ${groupNames}.`
        : t`${userName} has Download results set to No on ${tableName}.`;
  }
}

function getExploreSentence(
  target: PreviewTarget,
  tableName: string,
  value: string,
  groupNames: string | null,
) {
  if (target.kind === "group") {
    const group = target.group.name;
    switch (value) {
      case DataPermissionValue.QUERY_BUILDER_AND_NATIVE:
        return groupNames
          ? t`A member of ${group} can explore ${tableName} with the query builder and native queries, from ${groupNames}.`
          : t`A member of ${group} can explore ${tableName} with the query builder and native queries.`;
      case DataPermissionValue.QUERY_BUILDER:
        return groupNames
          ? t`A member of ${group} can explore ${tableName} with the query builder, but not with native queries, from ${groupNames}.`
          : t`A member of ${group} can explore ${tableName} with the query builder, but not with native queries.`;
      default:
        return t`A member of ${group} can't explore ${tableName}.`;
    }
  }
  const userName = target.user.common_name;
  switch (value) {
    case DataPermissionValue.QUERY_BUILDER_AND_NATIVE:
      return groupNames
        ? t`${userName} can explore ${tableName} with the query builder and native queries, from ${groupNames}.`
        : t`${userName} can explore ${tableName} with the query builder and native queries.`;
    case DataPermissionValue.QUERY_BUILDER:
      return groupNames
        ? t`${userName} can explore ${tableName} with the query builder, but not with native queries, from ${groupNames}.`
        : t`${userName} can explore ${tableName} with the query builder, but not with native queries.`;
    default:
      return t`${userName} can't explore ${tableName}.`;
  }
}

type TableGroupsProps = Pick<
  TableDetailProps,
  "target" | "permission" | "table"
>;

function TableGroups({ target, permission, table }: TableGroupsProps) {
  const { value, groups } = table[permission];

  const getConclusion = () => {
    if (!isSameForAll(groups)) {
      return t`The most permissive group applies.`;
    }
    if (permission === "view-data" && value === DataPermissionValue.BLOCKED) {
      return target.kind === "group"
        ? t`A member of ${target.group.name} is blocked in every group they're in. To let them see this table, give one of those groups access.`
        : t`${target.user.common_name} is blocked in every group they're in. To let them see this table, give one of those groups access.`;
    }
    return getEveryGroupSentence(target, permission, value);
  };

  return (
    <GroupsCard
      groups={groups}
      getStatus={PERMISSION_STATUSES[permission]}
      conclusion={getConclusion()}
    />
  );
}

/** A value every group gives, other than a blocked View data, which has its own sentence */
function getEveryGroupSentence(
  target: PreviewTarget,
  permission: TablePermissionName,
  value: string,
) {
  const sentences = getEveryGroupSentences(target);
  switch (permission) {
    case "view-data":
      return value === DataPermissionValue.LEGACY_NO_SELF_SERVICE
        ? sentences.viewDataLegacy
        : sentences.viewDataCanView;
    case "create-queries":
      switch (value) {
        case DataPermissionValue.QUERY_BUILDER_AND_NATIVE:
          return sentences.createQueriesNative;
        case DataPermissionValue.QUERY_BUILDER:
          return sentences.createQueriesBuilder;
        default:
          return sentences.createQueriesNo;
      }
    case "download-results":
      switch (value) {
        case "one-million-rows":
          return sentences.downloadMillion;
        case "ten-thousand-rows":
          return sentences.downloadTenThousand;
        default:
          return sentences.downloadNo;
      }
  }
}

function getEveryGroupSentences(target: PreviewTarget) {
  if (target.kind === "group") {
    const group = target.group.name;
    return {
      viewDataLegacy: t`A member of ${group} has View data set to No self-service (Deprecated) in every group they're in.`,
      viewDataCanView: t`A member of ${group} has View data set to Can view in every group they're in.`,
      createQueriesNative: t`A member of ${group} has Create queries set to Query builder and native in every group they're in.`,
      createQueriesBuilder: t`A member of ${group} has Create queries set to Query builder only in every group they're in.`,
      createQueriesNo: t`A member of ${group} has Create queries set to No in every group they're in.`,
      downloadMillion: t`A member of ${group} has Download results set to 1 million rows in every group they're in.`,
      downloadTenThousand: t`A member of ${group} has Download results set to 10 thousand rows in every group they're in.`,
      downloadNo: t`A member of ${group} has Download results set to No in every group they're in.`,
    };
  }
  const userName = target.user.common_name;
  return {
    viewDataLegacy: t`${userName} has View data set to No self-service (Deprecated) in every group they're in.`,
    viewDataCanView: t`${userName} has View data set to Can view in every group they're in.`,
    createQueriesNative: t`${userName} has Create queries set to Query builder and native in every group they're in.`,
    createQueriesBuilder: t`${userName} has Create queries set to Query builder only in every group they're in.`,
    createQueriesNo: t`${userName} has Create queries set to No in every group they're in.`,
    downloadMillion: t`${userName} has Download results set to 1 million rows in every group they're in.`,
    downloadTenThousand: t`${userName} has Download results set to 10 thousand rows in every group they're in.`,
    downloadNo: t`${userName} has Download results set to No in every group they're in.`,
  };
}

function isSameForAll(groups: PermissionDebugGroupValue[]) {
  return new Set(groups.map((group) => group.value)).size < 2;
}

interface ResultCardProps {
  status: ValueStatus;
  children: string;
}

function ResultCard({ status, children }: ResultCardProps) {
  return (
    <SheetCard title={t`Result`}>
      <Flex gap="sm" align="flex-start" wrap="nowrap" py="sm">
        {status.icon && (
          <Icon name={status.icon} c={status.color} mt="xxs" flex="none" />
        )}
        <BodyText>{children}</BodyText>
      </Flex>
    </SheetCard>
  );
}

function SandboxCard({ sandbox }: { sandbox: PermissionDebugSandbox }) {
  return (
    <SheetCard title={t`Row and column security`}>
      <Fact label={t`Set by`}>
        <BodyText>{sandbox["group-name"]}</BodyText>
      </Fact>
      {sandbox.filters.length > 0 && (
        <Fact label={t`Rows`}>
          <Stack gap="sm">
            {sandbox.filters.map((filter) => (
              <Flex key={filter.attribute} align="center" gap="sm" wrap="wrap">
                <AttributeChip
                  name={filter.attribute}
                  value={filter.value || null}
                />
                <SmallText>{`→ ${filter.column}`}</SmallText>
              </Flex>
            ))}
          </Stack>
        </Fact>
      )}
      <Fact label={t`Columns`}>
        <BodyText>
          {sandbox["columns-limited?"]
            ? t`Limited by a saved question`
            : t`All columns`}
        </BodyText>
      </Fact>
    </SheetCard>
  );
}

interface ImpersonationCardProps {
  impersonation: PermissionDebugImpersonation;
}

function ImpersonationCard({ impersonation }: ImpersonationCardProps) {
  return (
    <SheetCard title={t`Connection impersonation`}>
      <Fact label={t`Set by`}>
        <BodyText>{impersonation["group-name"]}</BodyText>
      </Fact>
      <Fact label={t`Database role`}>
        <BodyText>{impersonation.value?.trim() || t`No value`}</BodyText>
      </Fact>
    </SheetCard>
  );
}

interface FactProps {
  label: string;
  children: ReactNode;
}

function Fact({ label, children }: FactProps) {
  return (
    <Box py="sm">
      <SmallText mb="sm">{label}</SmallText>
      {children}
    </Box>
  );
}

interface GroupsCardProps {
  groups: PermissionDebugGroupValue[];
  getStatus: (value: string) => ValueStatus;
  conclusion: string;
}

/** Every group's value, the ones that give the person theirs first */
function GroupsCard({ groups, getStatus, conclusion }: GroupsCardProps) {
  const hasWinner = !isSameForAll(groups);
  const sorted = [...groups].sort(
    (first, second) => Number(second["applies?"]) - Number(first["applies?"]),
  );

  return (
    <SheetCard title={t`Groups`}>
      {sorted.map((group) => (
        <Flex
          key={group["group-id"]}
          data-testid="group-value"
          align="center"
          justify="space-between"
          gap="sm"
          wrap="wrap"
          py="sm"
        >
          <Flex align="center" gap="sm" wrap="wrap">
            <BodyText>{group["group-name"]}</BodyText>
            {hasWinner && group["applies?"] && (
              <Badge variant="light">{t`Applies`}</Badge>
            )}
          </Flex>
          <Status status={getStatus(group.value)} />
        </Flex>
      ))}
      <SmallText fz="md" py="sm">
        {conclusion}
      </SmallText>
    </SheetCard>
  );
}
