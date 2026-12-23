import type { Editor } from "@tiptap/core";
import { t } from "ttag";

import type { EditorCapabilities } from "metabase/rich_text_editing/tiptap/EditorHost";

import type { CommandOption, CommandSection } from "./types";

export type MetabotCommandConfig = {
  name: string;
};

const TEXT_ONLY_NODE_NAMES = [
  "supportingText",
  "callout",
  "collapsibleSummary",
];

/** Returns false when the selection is in a node that holds only text blocks or inline content. */
export const canInsertBlockAtSelection = (editor: Editor): boolean =>
  !TEXT_ONLY_NODE_NAMES.some((name) => editor.isActive(name));

/** Returns true when the label or a keyword of `option` contains `query`. The case is ignored. */
export const matchesCommandQuery = (
  option: CommandOption,
  query: string,
): boolean => {
  const lowerQuery = query.toLowerCase();
  return [option.label, ...(option.keywords ?? [])].some((text) =>
    text.toLowerCase().includes(lowerQuery),
  );
};

export const getAllCommandSections = (
  metabotCommand: MetabotCommandConfig | null | undefined,
  capabilities: EditorCapabilities,
): CommandSection[] => {
  return [
    {
      items: [
        ...(metabotCommand && capabilities.canUseMetabot
          ? ([
              {
                icon: "metabot" as const,
                label: t`Ask ${metabotCommand.name}`,
                command: "metabot",
                isAllowedAtPosition: canInsertBlockAtSelection,
              },
            ] satisfies CommandSection["items"])
          : []),
        ...(capabilities.canEmbedCharts
          ? ([
              {
                icon: "lineandbar",
                label: t`Chart`,
                command: "embedQuestion",
                isAllowedAtPosition: canInsertBlockAtSelection,
              },
            ] satisfies CommandSection["items"])
          : []),
        {
          icon: "link",
          label: t`Link`,
          command: "linkTo",
        },
      ],
    },
    {
      title: t`Formatting`,
      items: [
        {
          text: "H1",
          label: t`Heading 1`,
          command: "heading1",
        },
        {
          text: "H2",
          label: t`Heading 2`,
          command: "heading2",
        },
        {
          text: "H3",
          label: t`Heading 3`,
          command: "heading3",
        },
        {
          icon: "list",
          label: t`Bullet list`,
          command: "bulletList",
        },
        {
          icon: "ordered_list",
          label: t`Numbered list`,
          command: "orderedList",
        },
        {
          icon: "quote",
          label: t`Quote`,
          command: "blockquote",
        },
        {
          icon: "code_block",
          label: t`Code block`,
          command: "codeBlock",
        },
        {
          icon: "info",
          label: t`Callout`,
          keywords: [t`note`, t`info`, t`warning`, t`alert`, t`highlight`],
          command: "callout",
          isAllowedAtPosition: canInsertBlockAtSelection,
        },
        {
          icon: "chevronright",
          label: t`Collapsible section`,
          keywords: [t`toggle`, t`details`, t`expand`, t`accordion`],
          command: "collapsibleSection",
          isAllowedAtPosition: canInsertBlockAtSelection,
        },
        {
          icon: "lines",
          label: t`Table of contents`,
          keywords: [t`toc`, t`outline`, t`headings`, t`navigation`],
          command: "tableOfContents",
          isAllowedAtPosition: canInsertBlockAtSelection,
        },
      ],
    },
  ];
};
