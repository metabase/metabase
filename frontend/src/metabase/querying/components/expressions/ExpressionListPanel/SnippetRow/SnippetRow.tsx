import { Box, Flex, Icon, UnstyledButton } from "metabase/ui";

import { UnsupportedTooltip } from "../UnsupportedTooltip";
import type { SnippetRowItem } from "../utils";

import S from "./SnippetRow.module.css";

type SnippetRowProps = {
  row: SnippetRowItem;
  onInsert: (row: SnippetRowItem) => void;
};

/** A disabled button gets no hover, so the tooltip of an unsupported snippet is on a wrapper. */
export function SnippetRow({ row, onInsert }: SnippetRowProps) {
  const button = (
    <UnstyledButton
      className={S.root}
      w="100%"
      px="xl"
      py="md"
      data-testid="expression-list-snippet"
      disabled={!row.isSupported}
      onClick={() => onInsert(row)}
    >
      <Flex component="span" align="center" gap="sm" miw={0}>
        <Flex component="span" className={S.icon}>
          <Icon name="snippet" className={S.defaultIcon} aria-hidden />
          <Icon name="arrow_left_to_line" className={S.hoverIcon} aria-hidden />
        </Flex>
        <Box
          component="span"
          className={S.name}
          miw={0}
          fz="md"
          fw={700}
          lh="md"
        >
          {row.name}
        </Box>
      </Flex>
      <Box component="span" className={S.description} pl="xl" fz="sm" lh="sm">
        {row.description}
      </Box>
    </UnstyledButton>
  );

  if (row.isSupported) {
    return button;
  }
  return (
    <UnsupportedTooltip>
      <Box>{button}</Box>
    </UnsupportedTooltip>
  );
}
