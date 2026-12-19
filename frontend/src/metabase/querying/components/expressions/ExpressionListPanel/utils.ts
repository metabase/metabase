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
  getSnippetTabGroups,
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
};

export type ExpressionListRow = FunctionRowItem | SnippetRowItem;

export type ExpressionListSection = {
  name: string;
  blocks: ExpressionListRow[][];
};

export type ExpressionListDatabase = Pick<Database, "engine" | "features">;

/**
 * Unsupported functions stay in the list as unsupported. Snippets that call one are hidden.
 * Functions match by name, with the letters in order, or by alias. Rows also match by description.
 */
export function getExpressionListSections({
  expressionMode,
  tab,
  database,
  search,
}: {
  expressionMode: Lib.ExpressionMode;
  tab: ExpressionListTab;
  database: ExpressionListDatabase;
  search: string;
}): ExpressionListSection[] {
  const sections =
    tab === "functions"
      ? getFunctionSections(expressionMode, database)
      : getSnippetSections(expressionMode, database);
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
  expressionMode: Lib.ExpressionMode,
  database: ExpressionListDatabase,
): ExpressionListSection[] {
  const available = getAvailableClauseNames(expressionMode);
  return toSections(getFunctionGroups(), (name, group) =>
    toFunctionRows(name, group.icon, available, database),
  );
}

function getSnippetSections(
  expressionMode: Lib.ExpressionMode,
  database: ExpressionListDatabase,
): ExpressionListSection[] {
  const available = getAvailableClauseNames(expressionMode);
  return toSections(getSnippetTabGroups(expressionMode), (item, group) => {
    if (typeof item === "string") {
      return toFunctionRows(item, group.icon, available, database);
    }
    return isSnippetSupported(database, item.code)
      ? [{ ...item, type: "snippet", key: item.name }]
      : [];
  });
}

function getAvailableClauseNames(expressionMode: Lib.ExpressionMode) {
  return new Set(clausesForMode(expressionMode).map((clause) => clause.name));
}

function toFunctionRows(
  name: Lib.DefinedClauseName,
  groupIcon: IconName,
  available: ReadonlySet<Lib.DefinedClauseName>,
  database: ExpressionListDatabase,
): FunctionRowItem[] {
  if (!available.has(name)) {
    return [];
  }
  return [
    {
      type: "function",
      key: name,
      name,
      displayName: getClauseDefinition(name).displayName,
      icon: getFunctionIcon(name, groupIcon),
      summary: getShortSummary(name, { database }),
      isSupported: isClauseSupported(name, database),
    },
  ];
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
 *
 * Code that doesn't end with a column gets an empty last field. It keeps the snippet active on its
 * last column, so that Shift+Tab goes back and Tab moves to the end. Right after a column, that
 * field would grow with the text typed in the column.
 */
export function getSnippetTemplate(code: string) {
  const fields = lexify(code).filter((token) => token.type === FIELD);
  const withFields = fields.reduceRight(
    (template, token) =>
      `${template.slice(0, token.start)}\${${token.text}}${template.slice(token.end)}`,
    code,
  );
  const endsWithField = fields.at(-1)?.end === code.length;
  return endsWithField ? withFields : `${withFields}\${}`;
}
