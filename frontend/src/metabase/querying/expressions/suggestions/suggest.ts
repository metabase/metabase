import {
  type Completion,
  type CompletionContext,
  autocompletion,
} from "@codemirror/autocomplete";
import type { Extension } from "@codemirror/state";

import { isNotNull } from "metabase/utils/types";
import { isEmpty } from "metabase/utils/validate";
import type * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

export type SuggestOptions = {
  query: Lib.Query;
  stageIndex: number;
  database: Pick<Database, "features"> | undefined;
  expressionMode: Lib.ExpressionMode;
  availableColumns: Lib.ColumnMetadata[];
  availableMetrics?: Lib.MetricMetadata[];
  hasCodeAssistance?: boolean;
  /** Only used with `hasCodeAssistance`. */
  openExpressionList?: OpenExpressionList;
  /** Only used with `hasCodeAssistance`. */
  getColumnValues?: GetColumnValues;
};

import { getSupportedClauses } from "../clause";

import { suggestAggregations } from "./aggregations";
import { openWhenEmpty, suggestCommonFunctions } from "./common-functions";
import {
  type OpenExpressionList,
  withExpressionListOption,
} from "./expression-list";
import { suggestFields } from "./fields";
import { suggestFunctions } from "./functions";
import { suggestLiterals } from "./literals";
import { suggestMeasures } from "./measures";
import { suggestMetrics } from "./metrics";
import { placeholderTyping } from "./placeholder-typing";
import { argumentPlaceholders, isOnPlaceholder } from "./placeholders";
import { inSections } from "./sections";
import { suggestSegments } from "./segments";
import type { SyncCompletionSource } from "./types";
import { hasLettersInOrder } from "./util";
import { type GetColumnValues, suggestColumnValues } from "./values";

export function suggestions(options: SuggestOptions): Extension {
  if (options.hasCodeAssistance) {
    return assistedSuggestions(options);
  }
  return autocompletion({
    ...AUTOCOMPLETION_CONFIG,
    override: [
      combine(
        [
          suggestLiterals(),
          suggestFunctions(options),
          suggestAggregations(options),
          suggestFields(options),
          suggestMetrics(options),
          suggestMeasures(options),
          suggestSegments(options),
        ].filter(isNotNull),
      ),
    ],
  });
}

const AUTOCOMPLETION_CONFIG = {
  closeOnBlur: false,
  activateOnTyping: true,
  activateOnTypingDelay: 0,
};

function assistedSuggestions(options: SuggestOptions): Extension {
  const sources = [
    suggestCommonFunctions(options),
    quietOnPlaceholder(suggestFunctions(options)),
    quietOnPlaceholder(suggestAggregations(options)),
    suggestFields(options),
    quietOnPlaceholder(suggestLiterals()),
    quietOnPlaceholder(suggestMetrics(options)),
    quietOnPlaceholder(suggestMeasures(options)),
    quietOnPlaceholder(suggestSegments(options)),
  ].filter(isNotNull);
  const complete = inSections(combine(sources.map(withOwnFilter)));
  const columnValues = suggestColumnValues(options);
  const completion = autocompletion({
    ...AUTOCOMPLETION_CONFIG,
    override: [
      // values load in their own source, so the other suggestions don't wait for them
      columnValues?.source ?? null,
      options.openExpressionList !== undefined
        ? withExpressionListOption(
            complete,
            options.openExpressionList,
            options.expressionMode,
          )
        : complete,
    ].filter(isNotNull),
  });

  const clauses = getSupportedClauses(options);
  const getClause = (name: string) =>
    clauses.find(
      (clause) => clause.displayName.toLowerCase() === name.toLowerCase(),
    );
  return [
    completion,
    argumentPlaceholders(getClause),
    placeholderTyping(),
    openWhenEmpty(),
    options.expressionMode !== "filter"
      ? columnValues?.openInEmptyQuotes
      : null,
  ].filter(isNotNull);
}

function combine(sources: SyncCompletionSource[]) {
  return function complete(context: CompletionContext) {
    const results = sources
      .map((source) => source(context))
      .filter(isNotNull)
      .filter((result) => result.options.length > 0);
    // A matching reference can span words that other sources read as operators.
    const from = Math.min(...results.map((result) => result.from));
    const matches = results.filter((result) => result.from === from);
    if (!matches.length) {
      return null;
    }
    return {
      ...matches[0],
      options: matches.flatMap<Completion>((result) => result.options),
    };
  };
}

/**
 * Filters the options of a source that relies on CodeMirror's filter, which keeps the options
 * whose label has the typed letters in order. The combined result can't use that filter, because
 * it would drop the functions matched by an alias.
 */
function withOwnFilter(source: SyncCompletionSource): SyncCompletionSource {
  return (context) => {
    const result = source(context);
    if (isEmpty(result) || result.filter === false) {
      return result;
    }
    const word = context.state.sliceDoc(result.from, context.pos);
    return {
      ...result,
      options: result.options.filter((option) =>
        hasLettersInOrder(option.label, word),
      ),
      filter: false,
    };
  };
}

function quietOnPlaceholder(
  source: SyncCompletionSource | null,
): SyncCompletionSource | null {
  if (isEmpty(source)) {
    return null;
  }
  return (context) => (isOnPlaceholder(context.state) ? null : source(context));
}
