import { t } from "ttag";

import type {
  PermissionDebugAnswer,
  PermissionDebugCollection,
  PermissionDebugGroupValue,
  PermissionDebugReasons,
  PermissionDebugTable,
} from "metabase-types/api";

import type { PreviewTarget } from "../types";

export type TableStatus = "blocked" | "filtered" | "full-access";

export type Verdict =
  | { kind: "success" | "filtered" | "warning" | "error"; text: string }
  | { kind: "unknown"; text: string; examplesIntro: string };

/** The checks of one question: opening it and seeing its results */
export type QuestionAnswers = {
  read: PermissionDebugAnswer;
  query: PermissionDebugAnswer;
};

export function getVerdict(
  target: PreviewTarget,
  { read, query }: QuestionAnswers,
): Verdict {
  const sentences = getVerdictSentences(target);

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
      examplesIntro: t`Permission settings don't always give the answer, such as when a question:`,
    };
  }
  // The segment is empty when the query couldn't be prepared, so the tables' rules count too
  const isFiltered =
    query.segment.length > 0 ||
    getTablesWithStatus(query).some(({ status }) => status === "filtered");
  return {
    kind: isFiltered ? "filtered" : "success",
    text: sentences.canSee,
  };
}

// Whole sentences per kind: a translator can't fit a name phrase into a shared one
function getVerdictSentences(target: PreviewTarget) {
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

/** The tables, the ones the person has the most trouble with first */
export function getTablesWithStatus(query: PermissionDebugAnswer) {
  const order: Record<TableStatus, number> = {
    blocked: 0,
    filtered: 1,
    "full-access": 2,
  };
  return (query.reasons.tables ?? [])
    .map((table) => ({ table, status: getTableStatus(table, query) }))
    .sort((first, second) => order[first.status] - order[second.status]);
}

export function getTableStatus(
  table: PermissionDebugTable,
  query: PermissionDebugAnswer,
): TableStatus {
  if (table["view-data"].value === "blocked") {
    return "blocked";
  }
  const isImpersonated = getImpersonations(table, query.reasons).length > 0;
  return areRowsFiltered(table) || isImpersonated ? "filtered" : "full-access";
}

// Read from the rules, not from what preparing the query did, which fails for an unset attribute
function areRowsFiltered(table: PermissionDebugTable) {
  return getEnforcedSandboxes(table).length > 0 && !table["sql-only?"];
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

function usesSql(reasons: PermissionDebugReasons) {
  return (reasons["sql-cards"] ?? []).length > 0;
}

/** Row and column security rules never apply to SQL, which a person who has one should know */
export function shouldWarnAboutSql(reasons: PermissionDebugReasons) {
  return (
    usesSql(reasons) &&
    (reasons.tables ?? []).some((table) => table.sandboxes.length > 0)
  );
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
  const names = groups
    .filter((group) => group["applies?"])
    .map((group) => group["group-name"]);
  return names.length > 0 ? t`from ${names.join(", ")}` : null;
}
