import type { CompletionContext } from "@codemirror/autocomplete";

import { modelIconMap } from "metabase/common/utils/icon";
import * as Lib from "metabase-lib";

import { formatIdentifier } from "../identifier";

import { fuzzyMatcher, referenceTokenMatcher } from "./util";

export type Options = {
  query: Lib.Query;
  stageIndex: number;
};

export function suggestSegments({ query, stageIndex }: Options) {
  const segments = Lib.availableSegments(query, stageIndex)?.map((segment) => {
    const displayInfo = Lib.displayInfo(query, stageIndex, segment);
    return {
      type: "segment",
      displayLabel: displayInfo.longDisplayName,
      label: formatIdentifier(displayInfo.longDisplayName),
      icon: modelIconMap.segment,
    };
  });

  if (!segments) {
    return null;
  }

  const matchToken = referenceTokenMatcher(segments);
  const matcher = fuzzyMatcher(segments);

  return function (context: CompletionContext) {
    const source = context.state.doc.toString();
    const token = matchToken(source, context.pos);

    if (!token) {
      return null;
    }

    const word = token.text.replace(/^\[/, "").replace(/\]$/, "");
    if (word === "") {
      return {
        from: token.start,
        to: token.end,
        options: segments,
        filter: false,
      };
    }

    return {
      from: token.start,
      to: token.end,
      options: matcher(token.text),
    };
  };
}
