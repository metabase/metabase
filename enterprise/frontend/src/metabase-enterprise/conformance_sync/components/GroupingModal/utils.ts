import { msgid, ngettext, t } from "ttag";

import type {
  ConformanceDeclaration,
  ConformanceDeclarationKind,
  ConformanceDeclarationPreview,
  ConformanceDeclarationPreviewMember,
  ConformancePatternKeyKind,
  CreateConformanceDeclarationRequest,
  DatabaseId,
  PreviewConformanceDeclarationRequest,
} from "metabase-types/api";

/**
 * A member of the form by its key: the table id as a string for a partitioned table, the schema name for shards.
 * One string key lets both kinds share the member list, the sample select and the requests.
 */
export type MemberKey = string;

export function getMemberKey(
  member: ConformanceDeclarationPreviewMember,
): MemberKey {
  return "table_id" in member ? String(member.table_id) : member.schema;
}

export function getMemberLabel(
  member: ConformanceDeclarationPreviewMember,
): string {
  return "table_id" in member ? member.name : member.schema;
}

export function getDeclarationMemberKeys(
  declaration: ConformanceDeclaration,
): MemberKey[] {
  return declaration.kind === "PARTITION"
    ? declaration.table_ids.map(String)
    : declaration.schemas;
}

export function getDeclarationSampleKey(
  declaration: ConformanceDeclaration,
): MemberKey | null {
  return getSampleKey(declaration.kind, declaration);
}

export function getPreviewSampleKey(
  kind: ConformanceDeclarationKind,
  preview: ConformanceDeclarationPreview,
): MemberKey | null {
  return getSampleKey(kind, preview);
}

function getSampleKey(
  kind: ConformanceDeclarationKind,
  {
    sample_table_id,
    sample_schema,
  }: Pick<ConformanceDeclaration, "sample_table_id" | "sample_schema">,
): MemberKey | null {
  if (kind === "PARTITION") {
    return sample_table_id != null ? String(sample_table_id) : null;
  }
  return sample_schema;
}

export function getPreviewRequest({
  databaseId,
  kind,
  memberKeys,
  pattern,
  declarationId,
}: {
  databaseId: DatabaseId;
  kind: ConformanceDeclarationKind;
  memberKeys: MemberKey[];
  /** Left out of the request when empty, so that the preview suggests one. */
  pattern: string | undefined;
  declarationId: number | undefined;
}): PreviewConformanceDeclarationRequest {
  return {
    db_id: databaseId,
    kind,
    ...getMembersBody(kind, memberKeys),
    ...(pattern ? { pattern } : {}),
    ...(declarationId != null ? { declaration_id: declarationId } : {}),
  };
}

export function getSaveRequest({
  databaseId,
  kind,
  name,
  pattern,
  autoAdd,
  memberKeys,
  sampleKey,
}: {
  databaseId: DatabaseId;
  kind: ConformanceDeclarationKind;
  name: string;
  pattern: string;
  autoAdd: boolean;
  memberKeys: MemberKey[];
  sampleKey: MemberKey | null;
}): CreateConformanceDeclarationRequest {
  const sampleBody =
    kind === "PARTITION"
      ? { sample_table_id: sampleKey != null ? Number(sampleKey) : null }
      : { sample_schema: sampleKey };
  return {
    db_id: databaseId,
    kind,
    name: name.trim(),
    pattern: pattern.trim() || null,
    auto_add: autoAdd,
    ...getMembersBody(kind, memberKeys),
    ...sampleBody,
  };
}

function getMembersBody(
  kind: ConformanceDeclarationKind,
  memberKeys: MemberKey[],
): Pick<CreateConformanceDeclarationRequest, "table_ids" | "schemas"> {
  return kind === "PARTITION"
    ? { table_ids: memberKeys.map(Number) }
    : { schemas: memberKeys };
}

export function getKeyKindLabel(keyKind: ConformancePatternKeyKind): string {
  switch (keyKind) {
    case "DATE":
      return t`Date`;
    case "YYYY_MM":
      return t`Month`;
    case "NUM":
      return t`Number`;
    case "KEY":
      return t`Word`;
  }
}

export function getModalTitle(
  kind: ConformanceDeclarationKind,
  isEditing: boolean,
): string {
  if (isEditing) {
    return t`Edit grouping`;
  }
  return kind === "PARTITION"
    ? t`Group as partitioned table`
    : t`Group as shards`;
}

export function getSubmitLabel(
  kind: ConformanceDeclarationKind,
  isEditing: boolean,
): string {
  if (isEditing) {
    return t`Save`;
  }
  return kind === "PARTITION" ? t`Group tables` : t`Group schemas`;
}

export function getSavedMessage(
  kind: ConformanceDeclarationKind,
  isEditing: boolean,
): string {
  if (isEditing) {
    return t`Grouping updated`;
  }
  return kind === "PARTITION"
    ? t`Tables grouped as a partitioned table`
    : t`Schemas grouped as shards`;
}

/** "Add new tables that match this pattern (3 more tables match now)". */
export function getAutoAddLabel(
  kind: ConformanceDeclarationKind,
  matchCount: number,
): string {
  if (kind === "PARTITION") {
    const label = t`Add new tables that match this pattern`;
    return matchCount > 0
      ? `${label} ${ngettext(
          msgid`(${matchCount} more table matches now)`,
          `(${matchCount} more tables match now)`,
          matchCount,
        )}`
      : label;
  }

  const label = t`Add new schemas that match this pattern`;
  return matchCount > 0
    ? `${label} ${ngettext(
        msgid`(${matchCount} more schema matches now)`,
        `(${matchCount} more schemas match now)`,
        matchCount,
      )}`
    : label;
}

/** "6 tables are the same in all shards, 2 differ". */
export function getShardTablesSummary(
  sameCount: number,
  differCount: number,
): string {
  const sameLabel = ngettext(
    msgid`${sameCount} table is the same in all shards`,
    `${sameCount} tables are the same in all shards`,
    sameCount,
  );
  return t`${sameLabel}, ${differCount} differ`;
}
