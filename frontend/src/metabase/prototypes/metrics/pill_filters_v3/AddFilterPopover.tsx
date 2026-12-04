import cx from "classnames";
import { useState } from "react";

import {
  ActionIcon,
  Box,
  Group,
  Icon,
  Popover,
  Stack,
  Text,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";

import type { BarItem } from "../explorer_v3/TokenBar";
import type { FormulaToken } from "../explorer_v3/formula";
import { NEW_SEGMENT_PREFIX } from "../explorer_v3/segments";

import S from "./AddFilterPopover.module.css";

type Term = Extract<FormulaToken, { kind: "term" }>;

type AddFilterPopoverProps = {
  formula: FormulaToken[];
  measureName: (id: string) => string;
} & (
  | {
      segmentsForTerm: (
        measureId: string,
        query: string,
        exclude: string[],
      ) => BarItem[];
      onPick: (termKey: string, item: BarItem) => void;
    }
  | {
      /** Instead of listing the pill's segments: the caller filters it. */
      onPickTerm: (termKey: string) => void;
    }
);

/**
 * The filter button on the right of the bar: pick a pill, then one of its
 * segments or New segment, or hand the pill to `onPickTerm`. Same result as
 * filtering from the pill itself.
 */
export function AddFilterPopover(props: AddFilterPopoverProps) {
  const { formula, measureName } = props;
  const [opened, setOpened] = useState(false);
  const [termKey, setTermKey] = useState<string | null>(null);
  const terms = formula.filter((token): token is Term => token.kind === "term");
  const term = terms.find((t) => t.key === termKey);
  const isHandOff = "onPickTerm" in props;

  const close = () => {
    setOpened(false);
    setTermKey(null);
  };

  const pickTerm = (key: string) => {
    if ("onPickTerm" in props) {
      close();
      props.onPickTerm(key);
    } else {
      setTermKey(key);
    }
  };

  return (
    <Popover
      opened={opened}
      onChange={(next) => (next ? setOpened(true) : close())}
      position="bottom-end"
      width={300}
      shadow="md"
    >
      <Popover.Target>
        <Tooltip label="Add filter" disabled={opened}>
          <UnstyledButton
            className={cx(S.trigger, { [S.active]: opened })}
            aria-label="Add filter"
            disabled={terms.length === 0}
            onClick={() => (opened ? close() : setOpened(true))}
          >
            <Icon name="filter_plus" />
          </UnstyledButton>
        </Tooltip>
      </Popover.Target>
      <Popover.Dropdown p={0}>
        <Group className={S.header} gap="xs" px="md" py="sm">
          {term && (
            <ActionIcon
              size="sm"
              variant="subtle"
              aria-label="Back"
              onClick={() => setTermKey(null)}
            >
              <Icon name="chevronleft" />
            </ActionIcon>
          )}
          <Text fw="bold" truncate>
            {term ? `Filter ${measureName(term.measureId)}` : "Add filter"}
          </Text>
        </Group>
        {term == null ? (
          <Stack gap={0} p="xs">
            {terms.map((t) => (
              <Option
                key={t.key}
                icon="ruler"
                label={measureName(t.measureId)}
                hint={
                  t.filters.length > 0
                    ? `${t.filters.length} filter${t.filters.length > 1 ? "s" : ""}`
                    : undefined
                }
                hasChevron={!isHandOff}
                onClick={() => pickTerm(t.key)}
              />
            ))}
          </Stack>
        ) : (
          "segmentsForTerm" in props && (
            <Stack gap={0} p="xs" mah={320} className={S.scroll}>
              {props
                .segmentsForTerm(term.measureId, "", term.filters)
                .map((item) => {
                  const isNew = item.id.startsWith(NEW_SEGMENT_PREFIX);
                  return (
                    <Option
                      key={item.id}
                      icon={isNew ? "add" : "segment"}
                      label={item.label}
                      hint={isNew ? undefined : item.description}
                      isAction={isNew}
                      onClick={() => {
                        props.onPick(term.key, item);
                        close();
                      }}
                    />
                  );
                })}
            </Stack>
          )
        )}
      </Popover.Dropdown>
    </Popover>
  );
}

function Option({
  icon,
  label,
  hint,
  hasChevron,
  isAction,
  onClick,
}: {
  icon: "ruler" | "segment" | "add";
  label: string;
  hint?: string;
  hasChevron?: boolean;
  isAction?: boolean;
  onClick: () => void;
}) {
  return (
    <UnstyledButton className={S.option} px="sm" py="xs" onClick={onClick}>
      <Group gap="sm" wrap="nowrap">
        <Icon name={icon} c={isAction ? "text-brand" : "text-secondary"} />
        <Box miw={0} flex={1}>
          <Text
            fw={isAction ? "bold" : 500}
            c={isAction ? "text-brand" : undefined}
          >
            {label}
          </Text>
          {hint && (
            <Text size="sm" c="text-secondary" truncate>
              {hint}
            </Text>
          )}
        </Box>
        {hasChevron && <Icon name="chevronright" c="text-secondary" />}
      </Group>
    </UnstyledButton>
  );
}
