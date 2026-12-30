import type { ReactNode } from "react";
import { t } from "ttag";

import {
  getMappingOptionByTarget,
  getParameterMappingOptions,
} from "metabase/parameters/utils/mapping-options";
import type { QueryEditorDataPickerItem } from "metabase/querying/editor/types";
import { Group, Icon, type SelectProps, Tooltip } from "metabase/ui";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type {
  CardId,
  DatabaseId,
  DatasetQuery,
  GroupTableAccessPolicyWrite,
  ParameterTarget,
  SandboxQuestion,
  StructuredUserAttributes,
  Tenant,
  UnsavedCard,
  UserAttributeKey,
} from "metabase-types/api";
import {
  isDimensionTarget,
  isStructuredDimensionTarget,
  isTemplateTagTarget,
} from "metabase-types/guards";

import type {
  AttributeRemappingsDraft,
  GroupTableAccessPolicyParams,
  MappingEditorEntry,
  MappingType,
} from "./types";

const TENANT_SLUG_ATTRIBUTE = "@tenant.slug";

const GET_USER_ATTRIBUTE_ICON_MAP: () => Record<string, ReactNode> = () => ({
  [TENANT_SLUG_ATTRIBUTE]: (
    <Tooltip label={t`This attribute is system defined`}>
      <Icon data-testid="system-defined-tooltip-icon" name="info" />
    </Tooltip>
  ),
});

export const getPolicyKeyFromParams = ({
  groupId,
  tableId,
}: GroupTableAccessPolicyParams) => `${groupId}:${tableId}`;

export const getPolicyKey = (
  policy: Pick<GroupTableAccessPolicyWrite, "group_id" | "table_id">,
) => `${policy.group_id}:${policy.table_id}`;

export const setsSandboxQuery = (write: GroupTableAccessPolicyWrite) =>
  write.query !== undefined;

export const getSandboxQueryCard = (query: DatasetQuery): UnsavedCard => ({
  display: "table",
  dataset_query: query,
  visualization_settings: {},
});

export const getReachedQuestions = (
  questionIds: CardId[],
  questions: SandboxQuestion[],
): SandboxQuestion[] => {
  const questionById = new Map(
    questions.map((question) => [question.id, question]),
  );
  const reachedIds = new Set<CardId>();
  const pendingIds = [...questionIds];
  while (pendingIds.length > 0) {
    const id = pendingIds.pop();
    const question = id !== undefined ? questionById.get(id) : undefined;
    if (question !== undefined && !reachedIds.has(question.id)) {
      reachedIds.add(question.id);
      pendingIds.push(...question.question_ids);
    }
  }
  return questions.filter((question) => reachedIds.has(question.id));
};

export const getNewNativeSandboxQuery = (
  databaseId: DatabaseId,
  metadataProvider: Lib.MetadataProvider,
): DatasetQuery =>
  Lib.toJsQuery(Lib.nativeQuery(databaseId, metadataProvider, ""));

const getPickerItemDatabaseId = (item: QueryEditorDataPickerItem) => {
  if (item.model === "database") {
    return item.id;
  }
  if ("db_id" in item) {
    return item.db_id;
  }
  if ("database_id" in item) {
    return item.database_id;
  }
  return undefined;
};

export const isPickerItemOnOtherDatabase =
  (databaseId: DatabaseId) =>
  (item: QueryEditorDataPickerItem): boolean => {
    const itemDatabaseId = getPickerItemDatabaseId(item);
    return itemDatabaseId != null && itemDatabaseId !== databaseId;
  };

export const hasAnyRemapping = (remappings: AttributeRemappingsDraft) =>
  Object.keys(remappings).some((attribute) => attribute !== "");

export const EMPTY_REMAPPINGS: AttributeRemappingsDraft = { "": null };

// Without a stage number, a target is of the first stage.
const isFirstStageColumnTarget = (target: ParameterTarget) =>
  !isTemplateTagTarget(target) &&
  (!isStructuredDimensionTarget(target) ||
    (target[2]?.["stage-number"] ?? 0) === 0);

/**
 * `remappings` without those to a variable of a SQL query or to a column of a later stage. A table has neither, and
 * the query processor ignores them, which would show every row.
 */
export const getColumnRemappings = (
  remappings: AttributeRemappingsDraft,
): AttributeRemappingsDraft => {
  const columnRemappings = Object.fromEntries(
    Object.entries(remappings).filter(
      ([_attribute, target]) =>
        !Array.isArray(target) || isFirstStageColumnTarget(target),
    ),
  );
  return hasAnyRemapping(columnRemappings)
    ? columnRemappings
    : EMPTY_REMAPPINGS;
};

export const unsetMissingRemappingTargets = (
  remappings: AttributeRemappingsDraft,
  question: Question,
): AttributeRemappingsDraft => {
  const mappingOptions = getParameterMappingOptions(
    question,
    null,
    question.card(),
    null,
    null,
    { includeSensitiveFields: true },
  );
  return Object.fromEntries(
    Object.entries(remappings).map(([attribute, target]) => [
      attribute,
      Array.isArray(target) &&
      getMappingOptionByTarget(
        mappingOptions,
        withNativeStageNumber(target),
        question,
      ) == null
        ? null
        : target,
    ]),
  );
};

// Older field filter remappings were stored without a stage number.
const withNativeStageNumber = (target: ParameterTarget): ParameterTarget =>
  isDimensionTarget(target) &&
  !isStructuredDimensionTarget(target) &&
  target.length === 2
    ? [target[0], target[1], { "stage-number": 0 }]
    : target;

export const getAttributesWithoutTarget = (
  remappings: AttributeRemappingsDraft,
): UserAttributeKey[] =>
  Object.entries(remappings)
    .filter(([attribute, target]) => attribute !== "" && !Array.isArray(target))
    .map(([attribute]) => attribute);

export const hasRemappingWithoutTarget = (
  remappings: AttributeRemappingsDraft,
) => getAttributesWithoutTarget(remappings).length > 0;

export const renderUserAttributesForSelect: SelectProps["renderOption"] = ({
  option,
}) => (
  <Group flex="1" gap="xxs" justify="space-between">
    {option.label}
    {GET_USER_ATTRIBUTE_ICON_MAP()[option.value]}
  </Group>
);

// this needs to return a new array instead of mutating the original
// in order to trigger a re-render
export const addEntry = <T,>(entries: MappingEditorEntry<T>[]) => {
  return [...entries, { key: "", value: "" }];
};

export const removeEntry = <T,>(
  entries: MappingEditorEntry<T>[],
  index: number,
) => {
  return entries.toSpliced(index, 1);
};

export const replaceEntryValue = <T,>(
  entries: MappingEditorEntry<T>[],
  index: number,
  newValue: T,
) => {
  const newEntries = [...entries];
  newEntries[index].value = newValue;
  return newEntries;
};

export const replaceEntryKey = <T,>(
  entries: MappingEditorEntry<T>[],
  index: number,
  newKey: string,
) => {
  const newEntries = [...entries];
  newEntries[index].key = newKey;
  return newEntries;
};

export const buildEntries = <T,>(
  mapping?: MappingType<T>,
): MappingEditorEntry<T>[] =>
  Object.entries(mapping ?? {}).map(([key, value]) => ({ key, value }));

export const buildMapping = <T,>(
  entries: MappingEditorEntry<T>[],
): MappingType<T> =>
  entries.reduce((memo: MappingType<T>, { key, value }) => {
    if (key) {
      memo[key] = value;
    }
    return memo;
  }, {});

export const getExtraAttributes = (
  structuredAttributes?: StructuredUserAttributes,
  tenant?: Tenant,
): StructuredUserAttributes | undefined => {
  if (!tenant || structuredAttributes?.[TENANT_SLUG_ATTRIBUTE]) {
    return structuredAttributes;
  }

  // for newly created tenant users, we want to pre-populate their inherited attributes
  return {
    // the slug is system defined and frozen, matching what the backend returns for existing users
    [TENANT_SLUG_ATTRIBUTE]: {
      value: tenant.slug,
      source: "system",
      frozen: true,
    },
    ...Object.fromEntries(
      Object.entries(tenant.attributes ?? {}).map(([key, value]) => [
        key,
        {
          value,
          source: "tenant",
          frozen: false,
        },
      ]),
    ),
  };
};
