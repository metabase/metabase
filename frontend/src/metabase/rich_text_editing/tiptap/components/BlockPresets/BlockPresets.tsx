import type { Editor } from "@tiptap/core";
import { useMemo } from "react";
import { t } from "ttag";

import { useSelector } from "metabase/redux";
import { useEditorHost } from "metabase/rich_text_editing/tiptap/EditorHost";
import {
  EMBED_CHART_COMMAND,
  appendBlock,
  appendMetabotBlock,
  isBlockCommand,
} from "metabase/rich_text_editing/tiptap/extensions/Command/blockCommands";
import type {
  CommandOption,
  NewQuestionModals,
  NewQuestionOption,
} from "metabase/rich_text_editing/tiptap/extensions/Command/types";
import type { MetabotCommandConfig } from "metabase/rich_text_editing/tiptap/extensions/Command/utils";
import { Box, Icon, Menu } from "metabase/ui";

import { BlockPresetButton } from "./BlockPresetButton";
import S from "./BlockPresets.module.css";
import { ChartPreset } from "./ChartPreset";
import { type BlockPreset, getBlockPresets } from "./utils";

export interface BlockPresetsProps {
  editor: Editor;
  newQuestionOptions: NewQuestionOption[];
  newQuestionModals: NewQuestionModals;
  metabotCommand?: MetabotCommandConfig | null;
}

export const BlockPresets = ({
  editor,
  newQuestionOptions,
  newQuestionModals,
  metabotCommand,
}: BlockPresetsProps) => {
  const host = useEditorHost();
  const { capabilities } = host;
  const document = useSelector(host.selectors.getCurrentDocument);
  const canAskMetabot =
    metabotCommand != null &&
    capabilities.canUseMetabot &&
    editor.schema.nodes.metabot !== undefined;

  const handleAskMetabot = () => {
    if (appendMetabotBlock(editor) && document) {
      host.analytics.trackAskMetabot(document);
    }
  };

  const presets = useMemo(() => getBlockPresets(capabilities), [capabilities]);

  const handleSelect = (option: CommandOption) => {
    if (isBlockCommand(option.command)) {
      appendBlock(editor, option.command);
    }
  };

  const renderPreset = (preset: BlockPreset) => {
    const [firstOption] = preset.options;

    if (firstOption.command === EMBED_CHART_COMMAND) {
      return (
        <ChartPreset
          key={preset.key}
          preset={preset}
          editor={editor}
          newQuestionOptions={newQuestionOptions}
          newQuestionModals={newQuestionModals}
        />
      );
    }

    if (preset.options.length === 1) {
      return (
        <BlockPresetButton
          key={preset.key}
          preset={preset}
          onClick={() => handleSelect(firstOption)}
        />
      );
    }

    return (
      <Menu key={preset.key} position="top-start">
        <Menu.Target>
          <BlockPresetButton preset={preset} />
        </Menu.Target>
        <Menu.Dropdown>
          {preset.options.map((option) => (
            <Menu.Item
              key={option.command}
              leftSection={
                option.icon ? (
                  <Icon name={option.icon} />
                ) : (
                  <Box component="span" className={S.iconText} aria-hidden>
                    {option.text}
                  </Box>
                )
              }
              onClick={() => handleSelect(option)}
            >
              {option.label}
            </Menu.Item>
          ))}
        </Menu.Dropdown>
      </Menu>
    );
  };

  return (
    <Box
      className={S.row}
      role="group"
      aria-label={t`Add a block to the end of the document`}
      data-testid="document-block-presets"
    >
      {presets.map(renderPreset)}
      {canAskMetabot && (
        <BlockPresetButton
          preset={{ label: t`Ask ${metabotCommand.name}`, icon: "metabot" }}
          onClick={handleAskMetabot}
        />
      )}
    </Box>
  );
};
