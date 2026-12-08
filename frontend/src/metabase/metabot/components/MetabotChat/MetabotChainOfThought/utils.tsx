import { Fragment } from "react";
import { P, isMatching, match } from "ts-pattern";
import { msgid, ngettext, t } from "ttag";

import type { SearchResultItem } from "metabase/api/ai-streaming/schemas";
import { isEmbedding } from "metabase/embedding/config";
import { MarkdownSmartLink } from "metabase/metabot/components/AIMarkdown/components/MarkdownSmartLink";
import { getToolMessage } from "metabase/metabot/constants";
import type {
  MetabotAgentChainOfThoughtMessage,
  MetabotChainStep,
  MetabotSearchResults,
} from "metabase/metabot/state";
import type { SmartLinkEntityRef } from "metabase/rich_text_editing/tiptap/extensions/SmartLink/use-smart-link-entity";
import { mbProtocolModelToSuggestionModel } from "metabase/rich_text_editing/tiptap/extensions/shared/suggestionUtils";
import {
  METABSE_PROTOCOL_MD_LINK,
  parseMetabaseProtocolMarkdownLink,
} from "metabase/urls";
import { isNotNull } from "metabase/utils/types";

import {
  CONSTRUCT_NOTEBOOK_QUERY_TOOL_NAME,
  RESOURCE_TOOL_NAME,
  SAVE_ENTITY_TOOL_NAME,
  SEARCH_TOOL_NAME,
} from "./constants";

export type ToolChainStep = MetabotChainStep & { kind: "tool" };
export type ReasoningChainStep = MetabotChainStep & { kind: "reasoning" };

const SEARCH_MODEL_BY_METABOT_TYPE: Record<string, string> = {
  question: "card",
  model: "dataset",
};
export const toSearchModel = (type: string) =>
  SEARCH_MODEL_BY_METABOT_TYPE[type] ?? type;

export const resultContextParts = (result: SearchResultItem): string[] => {
  if (result.collection?.name) {
    return [result.collection.name];
  }
  return [result.database_name, result.database_schema].filter(
    (part): part is string => Boolean(part),
  );
};

export const activeToolLabel = (name: string) =>
  getToolMessage(name)?.active() ?? t`Thinking`;
export const doneToolLabel = (name: string) =>
  getToolMessage(name)?.done() ?? activeToolLabel(name);
export const isHiddenTool = (name: string) => {
  const message = getToolMessage(name);
  return !!message && message.active() === undefined;
};

const parseArgs = (args: string): unknown => {
  try {
    return JSON.parse(args);
  } catch {
    return undefined;
  }
};

// A build with a non-null `row_limit` also runs the query and reads its rows.
const isBuildWithRows = ({ name, args }: ToolChainStep) =>
  name === CONSTRUCT_NOTEBOOK_QUERY_TOOL_NAME &&
  args !== undefined &&
  isMatching({ row_limit: P.nonNullable }, parseArgs(args));

/** The label of a tool step without a title, in the active or the done tense. */
export const toolStepLabel = (step: ToolChainStep, done: boolean): string => {
  if (isBuildWithRows(step)) {
    return done ? t`Created and ran a query` : t`Creating and running a query`;
  }
  return done ? doneToolLabel(step.name) : activeToolLabel(step.name);
};

export type TitleSegment =
  | { type: "text"; text: string }
  | ({ type: "link"; name: string } & SmartLinkEntityRef);

export const splitTitle = (title: string): TitleSegment[] => {
  const re = new RegExp(METABSE_PROTOCOL_MD_LINK.source, "g");
  const segments: TitleSegment[] = [];
  let lastIndex = 0;
  for (const match of title.matchAll(re)) {
    const start = match.index;
    if (start > lastIndex) {
      segments.push({ type: "text", text: title.slice(lastIndex, start) });
    }
    const parsed = parseMetabaseProtocolMarkdownLink(match[0]);
    segments.push(
      parsed
        ? {
            type: "link",
            id: parsed.id,
            name: parsed.name,
            model: mbProtocolModelToSuggestionModel(parsed.model),
          }
        : { type: "text", text: match.groups?.name ?? match[0] },
    );
    lastIndex = start + match[0].length;
  }
  if (lastIndex < title.length) {
    segments.push({ type: "text", text: title.slice(lastIndex) });
  }
  return segments;
};

export const renderTitle = (title: string) =>
  splitTitle(title).map((seg, i) =>
    seg.type === "link" ? (
      <MarkdownSmartLink
        key={i}
        id={seg.id}
        name={seg.name}
        model={seg.model}
      />
    ) : (
      <Fragment key={i}>{seg.text}</Fragment>
    ),
  );

export const titledToolLabel = (
  step: ToolChainStep,
  done: boolean,
): string | null => {
  const { title } = step;
  if (!title) {
    return null;
  }
  return match(step.name)
    .with(SEARCH_TOOL_NAME, () =>
      done ? t`Searched for ${title}` : t`Searching for ${title}`,
    )
    .with(RESOURCE_TOOL_NAME, () =>
      done ? t`Read ${title}` : t`Reading ${title}`,
    )
    .with(SAVE_ENTITY_TOOL_NAME, () =>
      done ? t`Saved ${title}` : t`Saving ${title}`,
    )
    .otherwise(() => title);
};

export const searchResultCount = ({
  totalCount,
  results,
}: MetabotSearchResults) => {
  if (totalCount === 0) {
    return t`No results`;
  }
  const closeCount = results.filter((result) => !result.weak_match).length;
  if (closeCount < results.length) {
    if (closeCount === 0) {
      return t`No close matches`;
    }
    return ngettext(
      msgid`${closeCount} close match`,
      `${closeCount} close matches`,
      closeCount,
    );
  }
  return ngettext(
    msgid`${totalCount} result`,
    `${totalCount} results`,
    totalCount,
  );
};

const previewLabel = (step: MetabotChainStep): string | undefined =>
  match(step)
    .with({ kind: "reasoning" }, ({ text }) =>
      text.trim() ? t`Thinking` : undefined,
    )
    .with(
      { kind: "tool", name: RESOURCE_TOOL_NAME },
      () => t`Reading resources`,
    )
    .with({ kind: "tool" }, (toolStep) =>
      isHiddenTool(toolStep.name) ? undefined : toolStepLabel(toolStep, false),
    )
    .exhaustive();

export const latestPreviewLabel = (steps: MetabotChainStep[]): string =>
  steps.map(previewLabel).filter(isNotNull).at(-1) ?? t`Thinking`;

export const isToolStep = (step: MetabotChainStep): step is ToolChainStep =>
  step.kind === "tool";

export const isRenderableStep = (step: MetabotChainStep) =>
  isToolStep(step)
    ? !!step.title || !!step.searchResults || !isHiddenTool(step.name)
    : !!step.text;

export const isResourceStep = (step: MetabotChainStep): step is ToolChainStep =>
  isToolStep(step) && step.name === RESOURCE_TOOL_NAME;

export type DisplayItem =
  | { kind: "reasoning"; step: ReasoningChainStep; index: number }
  | { kind: "tool"; step: ToolChainStep; index: number }
  | { kind: "resourceGroup"; steps: ToolChainStep[]; index: number };

const isGroupableResourceStep = (step: MetabotChainStep) =>
  isResourceStep(step) && step.status !== "errored";

const groupConsecutiveResources = (
  steps: MetabotChainStep[],
): MetabotChainStep[][] =>
  steps.reduce<MetabotChainStep[][]>((groups, step) => {
    const last = groups.at(-1);
    if (
      last &&
      isGroupableResourceStep(step) &&
      isGroupableResourceStep(last[0])
    ) {
      return [...groups.slice(0, -1), [...last, step]];
    }
    return [...groups, [step]];
  }, []);

const toDisplayItem = (
  group: MetabotChainStep[],
  index: number,
): DisplayItem => {
  const [first] = group;
  if (first.kind === "reasoning") {
    return { kind: "reasoning", step: first, index };
  }
  const resources = group.filter(isResourceStep);
  return resources.length > 1
    ? { kind: "resourceGroup", steps: resources, index }
    : { kind: "tool", step: first, index };
};

const isRenderableItem = (item: DisplayItem): boolean =>
  item.kind === "resourceGroup" || isRenderableStep(item.step);

const redactStep = (step: MetabotChainStep): MetabotChainStep =>
  step.kind === "reasoning"
    ? { ...step, text: "" }
    : { ...step, title: undefined, searchResults: undefined };

export const buildDisplayItems = (steps: MetabotChainStep[]): DisplayItem[] => {
  const groups = groupConsecutiveResources(
    isEmbedding() ? steps.map(redactStep) : steps,
  );
  return groups
    .map((group, groupIndex) => {
      const stepIndex = groups.slice(0, groupIndex).flat().length;
      return toDisplayItem(group, stepIndex);
    })
    .filter(isRenderableItem);
};

/**
 * Whether `MetabotChainOfThought` renders anything for the block. A settled block renders nothing when
 * none of its steps can show, and never without reasoning support.
 */
export const isChainOfThoughtShown = (
  part: MetabotAgentChainOfThoughtMessage,
  supportsReasoning: boolean,
): boolean =>
  !part.finished ||
  (supportsReasoning && buildDisplayItems(part.steps).length > 0);

export const soleReasoningStep = (
  items: DisplayItem[],
): ReasoningChainStep | null => {
  const [only] = items;
  return items.length === 1 && only.kind === "reasoning" ? only.step : null;
};

export const settledReasoningLabel = (): string => t`Thought about it`;

export const settledHeader = (thinkingOnly: boolean): string =>
  thinkingOnly ? settledReasoningLabel() : t`Worked on it`;
