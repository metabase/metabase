import {
  type ExpressionSuggestion,
  clausesForMode,
  functionMatcher,
  getClauseDefinition,
  getFunctionSummary,
  getMBQLName,
  isClauseSupported,
} from "metabase/querying/expressions";
import type * as Lib from "metabase-lib";
import type { Database, IconName } from "metabase-types/api";

import {
  type ExpressionListGroup,
  type SnippetItem,
  getFunctionGroups,
  getFunctionIcon,
  getSnippetGroups,
} from "./content";

export type ExpressionListTab = "functions" | "snippets";

export type FunctionRowItem = {
  type: "function";
  key: string;
  name: Lib.DefinedClauseName;
  displayName: string;
  icon: IconName;
  summary: string | undefined;
  isSupported: boolean;
  /** The alias that the search matched, which the name doesn't show. */
  matchedAlias?: string;
};

export type SnippetRowItem = SnippetItem & {
  type: "snippet";
  key: string;
  /** False when the snippet calls a function that the database doesn't support. */
  isSupported: boolean;
};

export type ExpressionListRow = FunctionRowItem | SnippetRowItem;

export type ExpressionListSection = {
  name: string;
  blocks: ExpressionListRow[][];
};

type DatabaseFeatures = Pick<Database, "engine" | "features"> | undefined;

/**
 * The sections of a tab, filtered by the search. Unsupported functions, and the snippets that
 * call one, stay in the list as unsupported.
 *
 * Functions match like in autocomplete: by name, with the letters in order, or by alias. Rows
 * also match by their description.
 */
export function getExpressionListSections({
  tab,
  database,
  search,
}: {
  tab: ExpressionListTab;
  database: DatabaseFeatures;
  search: string;
}): ExpressionListSection[] {
  const sections =
    tab === "functions"
      ? getFunctionSections(database)
      : getSnippetSections(database);
  const text = search.trim().toLowerCase();
  if (text === "") {
    return sections;
  }

  const rows = sections.flatMap((section) => section.blocks.flat());
  const matchedFunctions = new Map(
    functionMatcher(rows.flatMap(toSuggestion))(text).map((suggestion) => [
      suggestion.clauseName,
      suggestion,
    ]),
  );
  const describes = (row: ExpressionListRow) => {
    const description = row.type === "function" ? row.summary : row.description;
    return description?.toLowerCase().includes(text) ?? false;
  };
  const filterRow = (row: ExpressionListRow): ExpressionListRow[] => {
    if (row.type === "snippet") {
      const isMatch = row.name.toLowerCase().includes(text) || describes(row);
      return isMatch ? [row] : [];
    }
    const match = matchedFunctions.get(row.name);
    if (match != null) {
      return [{ ...row, matchedAlias: match.matchedAlias }];
    }
    return describes(row) ? [row] : [];
  };

  return sections.flatMap((section) => {
    const blocks = section.blocks
      .map((rows) => rows.flatMap(filterRow))
      .filter((rows) => rows.length > 0);
    return blocks.length > 0 ? [{ name: section.name, blocks }] : [];
  });
}

function getFunctionSections(
  database: DatabaseFeatures,
): ExpressionListSection[] {
  const available = new Set(
    clausesForMode("expression").map((clause) => clause.name),
  );
  return toSections(getFunctionGroups(), (name, group) => {
    if (!available.has(name)) {
      return [];
    }
    const clause = getClauseDefinition(name);
    return [
      {
        type: "function",
        key: name,
        name,
        displayName: clause.displayName,
        icon: getFunctionIcon(name, group.icon),
        summary: getFunctionSummary(name, { database }),
        isSupported: isFunctionSupported(database, name),
      },
    ];
  });
}

function getSnippetSections(
  database: DatabaseFeatures,
): ExpressionListSection[] {
  return toSections(getSnippetGroups(), (snippet) => [
    {
      ...snippet,
      type: "snippet",
      key: snippet.name,
      isSupported: isSnippetSupported(database, snippet.code),
    },
  ]);
}

function toSections<T>(
  groups: ExpressionListGroup<T>[],
  toRows: (item: T, group: ExpressionListGroup<T>) => ExpressionListRow[],
): ExpressionListSection[] {
  return groups.flatMap((group) => {
    const blocks = group.blocks
      .map((items) => items.flatMap((item) => toRows(item, group)))
      .filter((rows) => rows.length > 0);
    return blocks.length > 0 ? [{ name: group.name, blocks }] : [];
  });
}

export function isFunctionSupported(
  database: DatabaseFeatures,
  name: Lib.DefinedClauseName,
) {
  return database == null || isClauseSupported(name, database);
}

const FUNCTION_CALL = /([A-Za-z]+)\(/g;

function isSnippetSupported(database: DatabaseFeatures, code: string) {
  return Array.from(code.matchAll(FUNCTION_CALL)).every(([, displayName]) => {
    const name = getMBQLName(displayName);
    return name == null || isFunctionSupported(database, name);
  });
}

function toSuggestion(row: ExpressionListRow): ExpressionSuggestion[] {
  if (row.type !== "function") {
    return [];
  }
  return [
    {
      type: "function",
      label: row.displayName,
      displayLabel: row.displayName,
      icon: row.icon,
      clauseName: row.name,
    },
  ];
}

const STRING_OR_REFERENCE = /"(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*'|\[[^\]]+\]/g;

/**
 * The snippet to insert for a formula, with each column reference as a field to fill in. The
 * same reference in several places is one field, so a column picked for it fills all of them.
 *
 * Brackets inside a string, like the `[0-9]` of a regular expression, stay text.
 */
export function getSnippetTemplate(code: string) {
  return code.replace(STRING_OR_REFERENCE, (match) =>
    match.startsWith("[") ? `\${${match}}` : match,
  );
}
