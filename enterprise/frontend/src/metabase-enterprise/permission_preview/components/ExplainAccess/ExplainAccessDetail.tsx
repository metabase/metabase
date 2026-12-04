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
  getCollectionName,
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
  const who = getPersonName(target);
  const status = getCollectionStatus(collection.value);
  const name = getCollectionName(collection, target);
  const applying = collection.groups.filter((group) => group["applies?"]);

  const getSentence = () => {
    const { value } = collection;
    if (value === "none") {
      return t`${who} can't open ${name}.`;
    }
    if (collection["by-rule"]) {
      return getCollectionRuleSentence(who, name, value);
    }
    const groupNames = isSameForAll(collection.groups)
      ? null
      : getSourceGroupNames(applying);
    return getCollectionAccessSentence(who, name, value, groupNames);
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
              ? getCollectionEveryGroupSentence(who, collection.value)
              : t`The most permissive group applies.`
          }
        />
      )}
    </Stack>
  );
}

type CollectionAccess = "curate" | "view";

function getCollectionRuleSentence(
  who: string,
  name: string,
  value: CollectionAccess,
) {
  switch (value) {
    case "curate":
      return t`${who} has Curate access to ${name}, by rule.`;
    case "view":
      return t`${who} has View access to ${name}, by rule.`;
  }
}

function getCollectionAccessSentence(
  who: string,
  name: string,
  value: CollectionAccess,
  groupNames: string | null,
) {
  switch (value) {
    case "curate":
      return groupNames
        ? t`${who} has Curate access to ${name}, from ${groupNames}.`
        : t`${who} has Curate access to ${name}.`;
    case "view":
      return groupNames
        ? t`${who} has View access to ${name}, from ${groupNames}.`
        : t`${who} has View access to ${name}.`;
  }
}

function getCollectionEveryGroupSentence(
  who: string,
  value: PermissionDebugCollection["value"],
) {
  switch (value) {
    case "curate":
      return t`${who} has collection access set to Curate in every group they're in.`;
    case "view":
      return t`${who} has collection access set to View in every group they're in.`;
    case "none":
      return t`${who} has collection access set to No access in every group they're in.`;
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
  const who = getPersonName(target);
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
    if (isBlocked) {
      return [t`${who} is blocked from ${database} / ${tableName}.`];
    }
    const limits = [
      ...sandboxes.map((sandbox) =>
        sandbox["columns-limited?"]
          ? t`${who} sees only the ${tableName} rows and columns that the saved question below returns.`
          : t`${who} sees only the ${tableName} rows that match the user attributes below.`,
      ),
      ...(impersonations.length > 0
        ? [t`${who} queries ${database} with the database role below.`]
        : []),
    ];
    if (limits.length > 0) {
      return limits;
    }
    if (permission === "create-queries") {
      return [
        getExploreSentence(who, tableName, value, getSourceGroupNames(groups)),
      ];
    }
    const groupNames = isSameForAll(groups)
      ? null
      : getSourceGroupNames(groups);
    return [
      permission === "view-data"
        ? getViewDataSentence(who, tableName, value, groupNames)
        : getDownloadResultsSentence(who, tableName, value, groupNames),
    ];
  };

  return (
    <ResultCard status={status}>
      {[...new Set(getSentences())].join(" ")}
    </ResultCard>
  );
}

/** View data other than blocked, which has its own sentence */
function getViewDataSentence(
  who: string,
  tableName: string,
  value: string,
  groupNames: string | null,
) {
  if (value === DataPermissionValue.LEGACY_NO_SELF_SERVICE) {
    return groupNames
      ? t`${who} has View data set to No self-service (Deprecated) on ${tableName}, from ${groupNames}.`
      : t`${who} has View data set to No self-service (Deprecated) on ${tableName}.`;
  }
  return groupNames
    ? t`${who} has View data set to Can view on ${tableName}, from ${groupNames}.`
    : t`${who} has View data set to Can view on ${tableName}.`;
}

function getDownloadResultsSentence(
  who: string,
  tableName: string,
  value: string,
  groupNames: string | null,
) {
  switch (value) {
    case "one-million-rows":
      return groupNames
        ? t`${who} has Download results set to 1 million rows on ${tableName}, from ${groupNames}.`
        : t`${who} has Download results set to 1 million rows on ${tableName}.`;
    case "ten-thousand-rows":
      return groupNames
        ? t`${who} has Download results set to 10 thousand rows on ${tableName}, from ${groupNames}.`
        : t`${who} has Download results set to 10 thousand rows on ${tableName}.`;
    default:
      return groupNames
        ? t`${who} has Download results set to No on ${tableName}, from ${groupNames}.`
        : t`${who} has Download results set to No on ${tableName}.`;
  }
}

function getExploreSentence(
  who: string,
  tableName: string,
  value: string,
  groupNames: string | null,
) {
  switch (value) {
    case DataPermissionValue.QUERY_BUILDER_AND_NATIVE:
      return groupNames
        ? t`${who} can explore ${tableName} with the query builder and native queries, from ${groupNames}.`
        : t`${who} can explore ${tableName} with the query builder and native queries.`;
    case DataPermissionValue.QUERY_BUILDER:
      return groupNames
        ? t`${who} can explore ${tableName} with the query builder, but not with native queries, from ${groupNames}.`
        : t`${who} can explore ${tableName} with the query builder, but not with native queries.`;
    default:
      return t`${who} can't explore ${tableName}.`;
  }
}

type TableGroupsProps = Pick<
  TableDetailProps,
  "target" | "permission" | "table"
>;

function TableGroups({ target, permission, table }: TableGroupsProps) {
  const who = getPersonName(target);
  const { value, groups } = table[permission];

  const getConclusion = () => {
    if (!isSameForAll(groups)) {
      return t`The most permissive group applies.`;
    }
    if (permission === "view-data" && value === DataPermissionValue.BLOCKED) {
      return t`${who} is blocked in every group they're in. To let them see this table, give one of those groups access.`;
    }
    return getEveryGroupSentence(who, permission, value);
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
  who: string,
  permission: TablePermissionName,
  value: string,
) {
  switch (permission) {
    case "view-data":
      return value === DataPermissionValue.LEGACY_NO_SELF_SERVICE
        ? t`${who} has View data set to No self-service (Deprecated) in every group they're in.`
        : t`${who} has View data set to Can view in every group they're in.`;
    case "create-queries":
      switch (value) {
        case DataPermissionValue.QUERY_BUILDER_AND_NATIVE:
          return t`${who} has Create queries set to Query builder and native in every group they're in.`;
        case DataPermissionValue.QUERY_BUILDER:
          return t`${who} has Create queries set to Query builder only in every group they're in.`;
        default:
          return t`${who} has Create queries set to No in every group they're in.`;
      }
    case "download-results":
      switch (value) {
        case "one-million-rows":
          return t`${who} has Download results set to 1 million rows in every group they're in.`;
        case "ten-thousand-rows":
          return t`${who} has Download results set to 10 thousand rows in every group they're in.`;
        default:
          return t`${who} has Download results set to No in every group they're in.`;
      }
  }
}

/** The person as a sentence's subject */
function getPersonName(target: PreviewTarget) {
  return target.kind === "user"
    ? target.user.common_name
    : t`A member of ${target.group.name}`;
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
