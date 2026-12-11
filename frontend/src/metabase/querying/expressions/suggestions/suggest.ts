import {
  type Completion,
  type CompletionContext,
  autocompletion,
} from "@codemirror/autocomplete";

import { isNotNull } from "metabase/utils/types";
import type * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

export type SuggestOptions = {
  query: Lib.Query;
  stageIndex: number;
  database: Pick<Database, "features"> | undefined;
  expressionMode: Lib.ExpressionMode;
  availableColumns: Lib.ColumnMetadata[];
  availableMetrics?: Lib.MetricMetadata[];
};

import { suggestAggregations } from "./aggregations";
import { suggestFields } from "./fields";
import { suggestFunctions } from "./functions";
import { suggestLiterals } from "./literals";
import { suggestMeasures } from "./measures";
import { suggestMetrics } from "./metrics";
import { suggestSegments } from "./segments";

export function suggestions(options: SuggestOptions) {
  const sources = [
    suggestLiterals(),
    suggestFunctions(options),
    suggestAggregations(options),
    suggestFields(options),
    suggestMetrics(options),
    suggestMeasures(options),
    suggestSegments(options),
  ].filter(isNotNull);

  function complete(context: CompletionContext) {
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
  }

  return autocompletion({
    closeOnBlur: false,
    activateOnTyping: true,
    activateOnTypingDelay: 0,
    override: [complete],
  });
}
