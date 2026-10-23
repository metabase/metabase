import {
  type ReactNode,
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useState,
} from "react";

import type {
  CardId,
  DatabaseId,
  VisualizationDisplay,
} from "metabase-types/api";

/**
 * Prototype: every saved chart in a document is a "notebook result" with an alias,
 * so other queries in the same document can build on it.
 */
export type NotebookResult = {
  cardId: CardId;
  name: string;
  display?: VisualizationDisplay;
  databaseId?: DatabaseId;
  alias: string;
};

type NotebookResultEntry = Omit<NotebookResult, "alias">;

type NotebookResultsContextValue = {
  results: NotebookResult[];
  register: (key: string, entry: NotebookResultEntry) => void;
  unregister: (key: string) => void;
};

const NO_RESULTS: NotebookResult[] = [];

const NotebookResultsContext = createContext<NotebookResultsContextValue>({
  results: NO_RESULTS,
  register: () => undefined,
  unregister: () => undefined,
});

const MAX_ALIAS_LENGTH = 40;

/** `Orders over time` → `orders_over_time` */
export const toResultAlias = (name: string): string => {
  const alias = name
    .toLowerCase()
    .normalize("NFKD")
    .replace(/[^a-z0-9]+/g, "_")
    .replace(/^_+|_+$/g, "")
    .slice(0, MAX_ALIAS_LENGTH)
    .replace(/_+$/, "");
  const base = alias || "result";
  return /^[0-9]/.test(base) ? `result_${base}` : base;
};

const assignAliases = (entries: NotebookResultEntry[]): NotebookResult[] => {
  const usedAliases = new Set<string>();
  const seenCardIds = new Set<CardId>();
  return entries.flatMap((entry) => {
    if (seenCardIds.has(entry.cardId)) {
      return [];
    }
    seenCardIds.add(entry.cardId);
    const base = toResultAlias(entry.name);
    let alias = base;
    for (let suffix = 2; usedAliases.has(alias); suffix++) {
      alias = `${base}_${suffix}`;
    }
    usedAliases.add(alias);
    return [{ ...entry, alias }];
  });
};

/** Collects the results registered by a document's charts and names them. */
export const NotebookResultsProvider = ({
  children,
}: {
  children: ReactNode;
}) => {
  const [entries, setEntries] = useState<Map<string, NotebookResultEntry>>(
    () => new Map(),
  );

  const register = useCallback((key: string, entry: NotebookResultEntry) => {
    setEntries((current) => {
      const existing = current.get(key);
      if (
        existing?.cardId === entry.cardId &&
        existing.name === entry.name &&
        existing.display === entry.display &&
        existing.databaseId === entry.databaseId
      ) {
        return current;
      }
      return new Map(current).set(key, entry);
    });
  }, []);

  const unregister = useCallback((key: string) => {
    setEntries((current) => {
      if (!current.has(key)) {
        return current;
      }
      const next = new Map(current);
      next.delete(key);
      return next;
    });
  }, []);

  const value = useMemo(
    () => ({
      results: assignAliases(Array.from(entries.values())),
      register,
      unregister,
    }),
    [entries, register, unregister],
  );

  return (
    <NotebookResultsContext.Provider value={value}>
      {children}
    </NotebookResultsContext.Provider>
  );
};

/** The results of the surrounding document; empty outside one. */
export const useNotebookResults = (): NotebookResult[] =>
  useContext(NotebookResultsContext).results;

/** Makes a chart a notebook result while it is mounted, and returns its alias. */
export const useNotebookResult = (
  key: string,
  entry: NotebookResultEntry | null,
): string | undefined => {
  const { results, register, unregister } = useContext(NotebookResultsContext);
  const cardId = entry?.cardId;
  const name = entry?.name;
  const display = entry?.display;
  const databaseId = entry?.databaseId;

  useEffect(() => {
    if (cardId == null || name == null) {
      return;
    }
    register(key, { cardId, name, display, databaseId });
    return () => unregister(key);
  }, [key, cardId, name, display, databaseId, register, unregister]);

  return results.find((result) => result.cardId === cardId)?.alias;
};

/** How SQL refers to a notebook result. */
export const formatResultReference = (alias: string) => `{{${alias}}}`;

const ALIAS_REFERENCE_PATTERN = /\{\{\s*([a-z0-9_]+)\s*\}\}|\{([a-z0-9_]+)\}/g;
const CARD_REFERENCE_PATTERN = /\{\{\s*#(\d+)(?:-[a-z0-9-]*)?\s*\}\}/g;

const toCardReferenceSlug = (alias: string) => alias.replace(/_/g, "-");

/** The results a query refers to by alias. */
export const getReferencedResults = (
  sql: string,
  results: NotebookResult[],
): NotebookResult[] => {
  const aliases = new Set(
    Array.from(sql.matchAll(ALIAS_REFERENCE_PATTERN), (match) =>
      String(match[1] ?? match[2]),
    ),
  );
  return results.filter((result) => aliases.has(result.alias));
};

/** Swaps `{{alias}}` (or `{alias}`) for the card reference the backend understands. */
export const resolveResultReferences = (
  sql: string,
  results: NotebookResult[],
): string =>
  sql.replace(
    ALIAS_REFERENCE_PATTERN,
    (match, doubleBraced?: string, singleBraced?: string) => {
      const alias = doubleBraced ?? singleBraced;
      const result = results.find((result) => result.alias === alias);
      return result
        ? `{{#${result.cardId}-${toCardReferenceSlug(result.alias)}}}`
        : match;
    },
  );

/** Swaps card references to notebook results back to their aliases, for editing. */
export const toResultReferences = (
  sql: string,
  results: NotebookResult[],
): string =>
  sql.replace(CARD_REFERENCE_PATTERN, (match, cardId: string) => {
    const result = results.find((result) => String(result.cardId) === cardId);
    return result ? formatResultReference(result.alias) : match;
  });
