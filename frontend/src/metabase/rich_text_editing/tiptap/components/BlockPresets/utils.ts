import { t } from "ttag";

import type { EditorCapabilities } from "metabase/rich_text_editing/tiptap/EditorHost";
import { EMBED_CHART_COMMAND } from "metabase/rich_text_editing/tiptap/extensions/Command/blockCommands";
import type { CommandOption } from "metabase/rich_text_editing/tiptap/extensions/Command/types";
import { getAllCommandSections } from "metabase/rich_text_editing/tiptap/extensions/Command/utils";
import type { IconName } from "metabase-types/api";

export interface BlockPreset {
  key: string;
  label: string;
  icon?: IconName;
  text?: string;
  /** More than one option makes the preset a menu of these options. */
  options: CommandOption[];
}

interface BlockPresetGroup {
  key: string;
  commands: string[];
  getLabel?: () => string;
  icon?: IconName;
  text?: string;
}

const getPresetGroups = (): BlockPresetGroup[] => [
  { key: "chart", commands: [EMBED_CHART_COMMAND] },
  {
    key: "heading",
    commands: ["heading1", "heading2", "heading3"],
    getLabel: () => t`Heading`,
    text: "H",
  },
  {
    key: "list",
    commands: ["bulletList", "orderedList"],
    getLabel: () => t`List`,
    icon: "list",
  },
  { key: "quote", commands: ["blockquote"] },
  { key: "code", commands: ["codeBlock"] },
];

/**
 * The presets of the row below the document content. Each preset takes its
 * options from the "/" command menu, so the names and icons stay the same in
 * both places, and a command that the host does not allow gives no preset.
 */
export function getBlockPresets(
  capabilities: EditorCapabilities,
): BlockPreset[] {
  const commandOptions = getAllCommandSections(null, capabilities).flatMap(
    (section) => section.items,
  );

  return getPresetGroups().flatMap((group) => {
    const options = commandOptions.filter((option) =>
      group.commands.includes(option.command),
    );
    const [firstOption] = options;
    if (firstOption === undefined) {
      return [];
    }
    return [
      {
        key: group.key,
        label: group.getLabel?.() ?? firstOption.label,
        icon: group.icon ?? (group.text ? undefined : firstOption.icon),
        text: group.text ?? firstOption.text,
        options,
      },
    ];
  });
}
