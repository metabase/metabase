import { t } from "ttag";

import type { EditorCapabilities } from "metabase/rich_text_editing/tiptap/EditorHost";

import type { CommandOption, CommandSection } from "./types";

export type MetabotCommandConfig = {
  name: string;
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
                isAllowedAtPosition: (editor) =>
                  !editor.isActive("supportingText"),
              },
            ] satisfies CommandSection["items"])
          : []),
        ...(capabilities.canEmbedCharts
          ? ([
              {
                icon: "lineandbar",
                label: t`Chart`,
                command: "embedQuestion",
                isAllowedAtPosition: (editor) =>
                  !editor.isActive("supportingText"),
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
          aliases: ["h1"],
          command: "heading1",
        },
        {
          text: "H2",
          label: t`Heading 2`,
          aliases: ["h2"],
          command: "heading2",
        },
        {
          text: "H3",
          label: t`Heading 3`,
          aliases: ["h3"],
          command: "heading3",
        },
        {
          icon: "list",
          label: t`Bullet list`,
          aliases: ["ul"],
          command: "bulletList",
        },
        {
          icon: "ordered_list",
          label: t`Numbered list`,
          aliases: ["ol"],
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
      ],
    },
  ];
};

export const isCommandOptionMatch = (option: CommandOption, query: string) => {
  const lowerQuery = query.toLowerCase();
  return (
    option.label.toLowerCase().includes(lowerQuery) ||
    (option.aliases ?? []).some((alias) => alias.startsWith(lowerQuery))
  );
};
