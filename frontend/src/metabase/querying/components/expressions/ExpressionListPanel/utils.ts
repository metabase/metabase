import {
  type ExpressionSuggestion,
  clausesForMode,
  functionMatcher,
  getClauseDefinition,
  getMBQLName,
  getShortSummary,
  isClauseSupported,
} from "metabase/querying/expressions";
import { CALL, FIELD, lexify } from "metabase/querying/expressions/pratt";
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
  matchedAlias?: string;
};

export type SnippetRowItem = SnippetItem & {
  type: "snippet";
  key: string;
  isSupported: boolean;
};

export type ExpressionListRow = FunctionRowItem | SnippetRowItem;

export type ExpressionListSection = {
  name: string;
  blocks: ExpressionListRow[][];
};

export type ExpressionListDatabase = Pick<Database, "engine" | "features">;

/**
 * Unsupported functions, and the snippets that call one, stay in the list as unsupported.
 * Functions match by name, with the letters in order, or by alias. Rows also match by description.
 */
export function getExpressionListSections({
  tab,
  database,
  search,
}: {
  tab: ExpressionListTab;
  database: ExpressionListDatabase;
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
    if (match !== undefined) {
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
  database: ExpressionListDatabase,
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
        summary: getShortSummary(name, { database }),
        isSupported: isClauseSupported(name, database),
      },
    ];
  });
}

function getSnippetSections(
  database: ExpressionListDatabase,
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

function isSnippetSupported(database: ExpressionListDatabase, code: string) {
  return lexify(code)
    .filter((token) => token.type === CALL)
    .every((token) => {
      const name = getMBQLName(token.text);
      return name === undefined || isClauseSupported(name, database);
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

/**
 * Each column reference becomes a snippet field. A repeated reference is one field, so a column
 * picked for it fills all of them. Brackets inside a string, like `"[0-9]+"`, stay text.
 */
export function getSnippetTemplate(code: string) {
  return lexify(code)
    .filter((token) => token.type === FIELD)
    .reduceRight(
      (template, token) =>
        `${template.slice(0, token.start)}\${${token.text}}${template.slice(token.end)}`,
      code,
    );
}
