import { t } from "ttag";

import {
  DataPermissionValue,
  type PermissionDebugAnswer,
  type PermissionDebugCollection,
  type PermissionDebugGroupValue,
  type PermissionDebugReasons,
  type PermissionDebugSqlDownloadGroup,
  type PermissionDebugTable,
} from "metabase-types/api";

import type { PreviewTarget } from "../types";

/** A table's View data as the permissions page words it */
export type TableStatus =
  | "blocked"
  | "sandboxed"
  | "impersonated"
  | "no-self-service"
  | "can-view";

export type Verdict =
  | { kind: "success" | "filtered" | "warning" | "error"; text: string }
  | { kind: "unknown"; text: string; examplesIntro: string };

/** An item whose panel says whether its data loads, and how */
export type DataItemType = "question" | "dashboard";

/** The checks of one question or dashboard: opening it and seeing its results */
export type ItemAnswers = {
  read: PermissionDebugAnswer;
  query: PermissionDebugAnswer;
};

export function getVerdict(
  target: PreviewTarget,
  { read, query }: ItemAnswers,
  itemType: DataItemType = "question",
): Verdict {
  const sentences = {
    question: getQuestionVerdictSentences,
    dashboard: getDashboardVerdictSentences,
  }[itemType](target, query.data);

  if (read.decision === "denied") {
    return { kind: "error", text: sentences.cannotOpen };
  }
  if (query.decision === "denied") {
    return { kind: "warning", text: sentences.cannotSeeResults };
  }
  if (query.decision === "undecided") {
    return {
      kind: "unknown",
      text: sentences.cannotTell,
      examplesIntro: {
        question: t`Permission settings don't always give the answer, such as when a question:`,
        dashboard: t`Permission settings don't always give the answer, such as when one of its cards:`,
      }[itemType],
    };
  }
  // The segment is empty when the query couldn't be prepared, so the tables' rules count too
  const isFiltered =
    query.segment.length > 0 ||
    getTablesWithStatus(query).some(
      ({ status }) => status === "sandboxed" || status === "impersonated",
    );
  return {
    kind: isFiltered ? "filtered" : "success",
    text: sentences.canSee,
  };
}

// Whole sentences per kind: a translator can't fit a name phrase into a shared one
function getQuestionVerdictSentences(target: PreviewTarget) {
  if (target.kind === "group") {
    const group = target.group.name;
    return {
      cannotOpen: t`A member of ${group} can't open this question.`,
      cannotSeeResults: t`A member of ${group} can open this question but can't see its results.`,
      canSee: t`A member of ${group} can see this question.`,
      cannotTell: t`Can't tell if a member of ${group} can see this question.`,
    };
  }
  const userName = target.user.common_name;
  return {
    cannotOpen: t`${userName} can't open this question.`,
    cannotSeeResults: t`${userName} can open this question but can't see its results.`,
    canSee: t`${userName} can see this question.`,
    cannotTell: t`Can't tell if ${userName} can see this question.`,
  };
}

function getDashboardVerdictSentences(
  target: PreviewTarget,
  {
    "cards-total": total = 0,
    "cards-blocked": blocked = 0,
  }: PermissionDebugAnswer["data"],
) {
  const seesNone = blocked === total;

  if (target.kind === "group") {
    const group = target.group.name;
    return {
      cannotOpen: t`A member of ${group} can't open this dashboard.`,
      cannotSeeResults: seesNone
        ? t`A member of ${group} can open this dashboard but can't see any of its cards.`
        : t`A member of ${group} can open this dashboard but can't see ${blocked} of its ${total} cards.`,
      canSee: t`A member of ${group} can see this dashboard.`,
      cannotTell: t`Can't tell if a member of ${group} can see this dashboard.`,
    };
  }
  const userName = target.user.common_name;
  return {
    cannotOpen: t`${userName} can't open this dashboard.`,
    cannotSeeResults: seesNone
      ? t`${userName} can open this dashboard but can't see any of its cards.`
      : t`${userName} can open this dashboard but can't see ${blocked} of its ${total} cards.`,
    canSee: t`${userName} can see this dashboard.`,
    cannotTell: t`Can't tell if ${userName} can see this dashboard.`,
  };
}

export function getCollectionVerdict(
  target: PreviewTarget,
  collection: PermissionDebugCollection,
): Verdict {
  if (target.kind === "group") {
    const group = target.group.name;
    const verdicts: Record<PermissionDebugCollection["value"], Verdict> = {
      curate: {
        kind: "success",
        text: t`A member of ${group} can curate this collection.`,
      },
      view: {
        kind: "success",
        text: t`A member of ${group} can view this collection.`,
      },
      none: {
        kind: "error",
        text: t`A member of ${group} can't open this collection.`,
      },
    };
    return verdicts[collection.value];
  }
  const userName = target.user.common_name;
  const verdicts: Record<PermissionDebugCollection["value"], Verdict> = {
    curate: {
      kind: "success",
      text: t`${userName} can curate this collection.`,
    },
    view: { kind: "success", text: t`${userName} can view this collection.` },
    none: { kind: "error", text: t`${userName} can't open this collection.` },
  };
  return verdicts[collection.value];
}

/** The tables, the ones the person has the most trouble with first */
export function getTablesWithStatus(query: PermissionDebugAnswer) {
  const order: Record<TableStatus, number> = {
    blocked: 0,
    sandboxed: 1,
    impersonated: 2,
    "no-self-service": 3,
    "can-view": 4,
  };
  return (query.reasons.tables ?? [])
    .map((table) => ({ table, status: getTableStatus(table, query) }))
    .sort((first, second) => order[first.status] - order[second.status]);
}

export function getTableStatus(
  table: PermissionDebugTable,
  query: Pick<PermissionDebugAnswer, "reasons">,
): TableStatus {
  const viewData = table["view-data"].value;
  if (viewData === DataPermissionValue.BLOCKED) {
    return "blocked";
  }
  // Read from the rules, not from what preparing the query did, which fails for an unset attribute
  if (getEnforcedSandboxes(table).length > 0) {
    return "sandboxed";
  }
  if (getImpersonations(table, query.reasons).length > 0) {
    return "impersonated";
  }
  return viewData === DataPermissionValue.LEGACY_NO_SELF_SERVICE
    ? "no-self-service"
    : "can-view";
}

export function getEnforcedSandboxes(table: PermissionDebugTable) {
  return table.sandboxes.filter((sandbox) => sandbox["enforced?"]);
}

export function getImpersonations(
  table: PermissionDebugTable,
  { impersonations = [] }: PermissionDebugReasons,
) {
  return impersonations.filter(
    (impersonation) =>
      impersonation["db-id"] === table["db-id"] && impersonation["enforced?"],
  );
}

export function usesSql(reasons: PermissionDebugReasons) {
  return (reasons["sql-cards"] ?? []).length > 0;
}

/**
 * Whether `table` sets a question's download at `level`: its level is `level`,
 * and it is the question's only table or the question's tables differ in level
 */
export function setsDownloadLimit(
  table: PermissionDebugTable,
  tables: PermissionDebugTable[],
  level: string,
) {
  const levels = new Set(tables.map((each) => each["download-results"].value));
  return (
    table["download-results"].value === level &&
    (tables.length === 1 || levels.size > 1)
  );
}

/** Why a group's SQL downloads stop at its level */
export function getSqlGroupReason(group: PermissionDebugSqlDownloadGroup) {
  if (group["limiting-table"] !== null) {
    return t`because of ${group["limiting-table"]}`;
  }
  return group.value === "one-million-rows"
    ? t`every table allows it`
    : t`set on every table`;
}

export function getCollectionName(
  collection: PermissionDebugCollection,
  target: PreviewTarget,
) {
  // Only their own personal collection is theirs by rule, and a group's stand-in has none
  const isOwnPersonal = collection["personal?"] && collection["by-rule"];

  return isOwnPersonal && target.kind === "user"
    ? t`${target.user.common_name}'s personal collection`
    : collection.name;
}

/** "from {group}", naming the groups that give the person their value */
export function getSourceText(groups: PermissionDebugGroupValue[]) {
  const names = getSourceGroupNames(groups);
  return names ? t`from ${names}` : null;
}

/** The names of the groups that give the person their value, or `null` when none does */
export function getSourceGroupNames(groups: PermissionDebugGroupValue[]) {
  const names = groups
    .filter((group) => group["applies?"])
    .map((group) => group["group-name"]);
  return names.length > 0 ? names.join(", ") : null;
}
