import {
  type ExpressionSuggestion,
  expressionModeSupportsClause,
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
  type SnippetTabItem,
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
  const sections = getSections(expressionMode, tab, database);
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

/** The tab that lists a function, so that Back from its details shows it. */
export function getFunctionTab(name: Lib.DefinedClauseName): ExpressionListTab {
  const isOnFunctionsTab = getFunctionGroups().some((group) =>
    group.blocks.some((names) => names.includes(name)),
  );
  return isOnFunctionsTab ? "functions" : "snippets";
}

function getSections(
  expressionMode: Lib.ExpressionMode,
  tab: ExpressionListTab,
  database: ExpressionListDatabase,
): ExpressionListSection[] {
  const groups: ExpressionListGroup<SnippetTabItem>[] =
    tab === "functions"
      ? getFunctionGroups()
      : getSnippetTabGroups(expressionMode);
  const toRows = (
    item: SnippetTabItem,
    groupIcon: IconName,
  ): ExpressionListRow[] => {
    if (typeof item !== "string") {
      return isSnippetSupported(database, item.code)
        ? [{ ...item, type: "snippet", key: item.name }]
        : [];
    }
    if (!expressionModeSupportsClause(expressionMode, item)) {
      return [];
    }
    return [
      {
        type: "function",
        key: item,
        name: item,
        displayName: getClauseDefinition(item).displayName,
        icon: getFunctionIcon(item, groupIcon),
        summary: getShortSummary(item, { database }),
        isSupported: isClauseSupported(item, database),
      },
    ];
  };

  return groups.flatMap((group) => {
    const blocks = group.blocks
      .map((items) => items.flatMap((item) => toRows(item, group.icon)))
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
