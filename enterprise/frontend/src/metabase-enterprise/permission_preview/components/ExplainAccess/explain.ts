import { msgid, ngettext, t } from "ttag";

import type {
  PermissionDebugAnswer,
  PermissionDebugCollection,
  PermissionDebugGroupValue,
  PermissionDebugProblem,
  PermissionDebugReasons,
  PermissionDebugTable,
} from "metabase-types/api";

export type TableStatus = "blocked" | "cant-load" | "filtered" | "full-access";

export type Verdict = {
  kind: "success" | "filtered" | "warning" | "error";
  text: string;
};

/** The checks of one question: opening it and seeing its results */
export type QuestionAnswers = {
  read: PermissionDebugAnswer;
  query: PermissionDebugAnswer;
};

export function getVerdict(
  userName: string,
  { read, query }: QuestionAnswers,
): Verdict {
  if (read.decision === "denied") {
    return { kind: "error", text: t`${userName} can't open this question.` };
  }
  if (query.outcome === "broken") {
    return { kind: "warning", text: t`Queries fail for ${userName}.` };
  }
  if (query.decision === "denied") {
    return {
      kind: "warning",
      text: t`${userName} can open this question but can't see its results.`,
    };
  }
  return {
    kind: query.outcome === "reshaped" ? "filtered" : "success",
    text: t`${userName} can see this question.`,
  };
}

/** The tables, the ones the person has the most trouble with first */
export function getTablesWithStatus(query: PermissionDebugAnswer) {
  const order: Record<TableStatus, number> = {
    blocked: 0,
    "cant-load": 0,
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
  if (getTableProblems(table, query.reasons).length > 0) {
    return "cant-load";
  }
  const isImpersonated = getImpersonations(table, query.reasons).length > 0;
  return areRowsFiltered(table, query) || isImpersonated
    ? "filtered"
    : "full-access";
}

function areRowsFiltered(
  table: PermissionDebugTable,
  { outcome, segment, reasons }: PermissionDebugAnswer,
) {
  if (getEnforcedSandboxes(table).length === 0) {
    return false;
  }
  // A query that fails rewrites nothing, so only a SQL question is ruled out
  return outcome === "broken"
    ? !usesSql(reasons)
    : segment.includes("sandboxed");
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

function getTableProblems(
  table: PermissionDebugTable,
  { problems = [] }: PermissionDebugReasons,
) {
  return problems.filter((problem) =>
    "table-id" in problem
      ? problem["table-id"] === table["table-id"]
      : problem["db-id"] === table["db-id"],
  );
}

/**
 * Why a table can't load, one paragraph per cause with its fix. A routing cause
 * has none: the route's own sentence says it.
 */
export function getTableProblemNotes(
  table: PermissionDebugTable,
  reasons: PermissionDebugReasons,
  userName: string,
) {
  const problems = getTableProblems(table, reasons);
  const causeNotes = problems.flatMap((problem) =>
    getCauseNote(problem, table),
  );
  const missing = getMissingAttributesNote(problems, table, reasons, userName);
  return missing ? [...causeNotes, missing] : causeNotes;
}

function getCauseNote(
  problem: PermissionDebugProblem,
  table: PermissionDebugTable,
): string[] {
  switch (problem.type) {
    case "conflicting-sandboxes": {
      const names = getEnforcedSandboxes(table)
        .filter((sandbox) => problem["group-ids"].includes(sandbox["group-id"]))
        .map((sandbox) => sandbox["group-name"]);
      const groups = formatList(names);
      const cause =
        names.length === 2
          ? t`${groups} both set row and column security on ${table.name}.`
          : t`${groups} all set row and column security on ${table.name}.`;
      return [
        `${cause} ${t`Keep one policy, or give one of the groups Can view on ${table.name}.`}`,
      ];
    }
    case "sandbox-and-impersonation": {
      const sandboxGroups = formatList(problem["sandbox-group-names"]);
      const impersonationGroups = formatList(
        problem["impersonation-group-names"],
      );
      return [
        `${t`Row and column security from ${sandboxGroups} and connection impersonation from ${impersonationGroups} both apply on ${table["db-name"]}.`} ${t`Keep one of the two policies.`}`,
      ];
    }
    case "query-error":
      return [problem.message];
    default:
      return [];
  }
}

function getMissingAttributesNote(
  problems: PermissionDebugProblem[],
  table: PermissionDebugTable,
  reasons: PermissionDebugReasons,
  userName: string,
) {
  const attributesByGroup = new Map<string, Set<string>>();
  problems.forEach((problem) => {
    if (problem.type !== "missing-attribute") {
      return;
    }
    // The cause is on this table for a security rule, else on its database for impersonation
    const policies =
      "table-id" in problem
        ? getEnforcedSandboxes(table).filter((sandbox) =>
            sandbox.filters.some(
              (filter) => filter.attribute === problem.attribute,
            ),
          )
        : getImpersonations(table, reasons).filter(
            (impersonation) => impersonation.attribute === problem.attribute,
          );
    policies.forEach((policy) => {
      const group = policy["group-name"];
      const attributes = attributesByGroup.get(group) ?? new Set<string>();
      attributesByGroup.set(group, attributes.add(problem.attribute));
    });
  });

  if (attributesByGroup.size === 0) {
    return null;
  }
  const sentences = Array.from(attributesByGroup, ([group, attributes]) => {
    const list = formatList([...attributes]);
    return ngettext(
      msgid`${group} needs the attribute ${list}, which ${userName} doesn't have.`,
      `${group} needs the attributes ${list}, which ${userName} doesn't have.`,
      attributes.size,
    );
  });
  const attributeCount = new Set(
    Array.from(attributesByGroup.values()).flatMap((names) => [...names]),
  ).size;
  const fix = ngettext(
    msgid`Set it on ${userName} in Admin › People, or in their sign-in provider.`,
    `Set them on ${userName} in Admin › People, or in their sign-in provider.`,
    attributeCount,
  );
  return `${sentences.join(" ")} ${fix}`;
}

/** "A", "A and B", "A, B and C": the way the design spec writes lists */
function formatList(names: string[]) {
  // en-GB for its list style, which has no comma before "and"
  return new Intl.ListFormat("en-GB", {
    style: "long",
    type: "conjunction",
  }).format(names);
}

export function getCollectionName(
  collection: PermissionDebugCollection,
  userName: string,
) {
  return collection["personal?"]
    ? t`${userName}'s personal collection`
    : collection.name;
}

/** "from {group}", naming the groups that give the person their value */
export function getSourceText(groups: PermissionDebugGroupValue[]) {
  const names = groups
    .filter((group) => group["applies?"])
    .map((group) => group["group-name"]);
  return names.length > 0 ? t`from ${names.join(", ")}` : null;
}
