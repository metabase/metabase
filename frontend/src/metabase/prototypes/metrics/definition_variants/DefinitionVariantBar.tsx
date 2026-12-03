import cx from "classnames";

import {
  DEFINITION_VARIANTS,
  type DefinitionVariant,
  resetDefinitionPrototypes,
  setDefinitionVariant,
  useDefinitionVariant,
} from "metabase/common/metrics/definition-prototype";
import type { MetricPageParams } from "metabase/common/metrics/types";
import { useParams } from "metabase/router";
import {
  FixedSizeIcon,
  Group,
  Menu,
  Text,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";

import S from "./DefinitionVariantBar.module.css";
import { EXAMPLES_BY_VARIANT, useChosenExample } from "./exampleChoice";

/**
 * Floating controls at the bottom: which example a prototype starts the
 * metric from, and which metric definition prototype the tabs show.
 */
export function DefinitionVariantBar() {
  const variant = useDefinitionVariant();
  const { cardId } = useParams<MetricPageParams>();

  return (
    <Group className={S.controls} gap="xs" wrap="nowrap">
      {variant !== "current" && cardId != null && (
        <ExamplePicker key={variant} variant={variant} cardId={cardId} />
      )}
      <Group className={S.bar} gap={2} p={3} wrap="nowrap">
        {DEFINITION_VARIANTS.map(({ value, label }) => (
          <UnstyledButton
            key={value}
            className={cx(S.option, { [S.selected]: value === variant })}
            px="md"
            py={6}
            aria-pressed={value === variant}
            onClick={() => setDefinitionVariant(value)}
          >
            <Text size="sm" c="inherit" fw={value === variant ? 700 : 400}>
              {label}
            </Text>
          </UnstyledButton>
        ))}
        <div className={S.divider} />
        <Tooltip label="Start the prototype drafts over">
          <UnstyledButton
            className={S.option}
            px="sm"
            py={6}
            aria-label="Reset prototypes"
            onClick={resetDefinitionPrototypes}
          >
            <FixedSizeIcon name="refresh" />
          </UnstyledButton>
        </Tooltip>
      </Group>
    </Group>
  );
}

function ExamplePicker({
  variant,
  cardId,
}: {
  variant: DefinitionVariant;
  cardId: string;
}) {
  const [exampleId, setExampleId] = useChosenExample(variant, cardId);
  const examples = EXAMPLES_BY_VARIANT[variant];
  const chosen = examples.find(({ id }) => id === exampleId);

  return (
    <Menu position="top" shadow="md" width={320}>
      <Menu.Target>
        <UnstyledButton className={S.bar} px="md" py={9}>
          <Group gap="xs" wrap="nowrap">
            <FixedSizeIcon name="metric" c="text-secondary" />
            <Text size="sm" fw={700} truncate maw="14rem">
              {chosen?.name ?? "This metric"}
            </Text>
            <FixedSizeIcon name="chevronup" c="text-secondary" />
          </Group>
        </UnstyledButton>
      </Menu.Target>
      <Menu.Dropdown>
        <Menu.Label>Start the definition from</Menu.Label>
        <Menu.Item
          leftSection={<FixedSizeIcon name="metric" />}
          rightSection={chosen == null && <FixedSizeIcon name="check" />}
          onClick={() => setExampleId(undefined)}
        >
          This metric
        </Menu.Item>
        <Menu.Divider />
        <Menu.Label>Examples</Menu.Label>
        {examples.map((example) => (
          <Tooltip
            key={example.id}
            label={example.hint}
            disabled={example.hint === ""}
            position="right"
            maw="24rem"
            multiline
            openDelay={300}
          >
            <Menu.Item
              rightSection={
                example.id === exampleId && <FixedSizeIcon name="check" />
              }
              onClick={() => setExampleId(example.id)}
            >
              {example.name}
            </Menu.Item>
          </Tooltip>
        ))}
      </Menu.Dropdown>
    </Menu>
  );
}
