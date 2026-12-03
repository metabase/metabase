import cx from "classnames";

import {
  DEFINITION_VARIANTS,
  type DefinitionVariant,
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
export function DefinitionVariantBar({
  options = DEFINITION_VARIANTS,
  value,
  onChange = setDefinitionVariant,
  exampleScope,
  emptyLabel = "This metric",
}: {
  options?: ReadonlyArray<{ value: DefinitionVariant; label: string }>;
  /** Defaults to the metric tabs' shared choice. */
  value?: DefinitionVariant;
  onChange?: (variant: DefinitionVariant) => void;
  /** Whose examples the picker sets; defaults to the metric in the URL. */
  exampleScope?: string;
  /** What starting from no example is called. */
  emptyLabel?: string;
}) {
  const sharedVariant = useDefinitionVariant();
  const variant = value ?? sharedVariant;
  const { cardId } = useParams<MetricPageParams>();
  const scope = exampleScope ?? cardId;

  return (
    <Group className={S.controls} gap="xs" wrap="nowrap">
      {variant !== "current" && scope != null && (
        <ExamplePicker
          key={variant}
          variant={variant}
          cardId={scope}
          emptyLabel={emptyLabel}
        />
      )}
      <Group className={S.bar} gap={2} p={3} wrap="nowrap">
        {options.map(({ value, label }) => (
          <UnstyledButton
            key={value}
            className={cx(S.option, { [S.selected]: value === variant })}
            px="md"
            py={6}
            aria-pressed={value === variant}
            onClick={() => onChange(value)}
          >
            <Text size="sm" c="inherit" fw={value === variant ? 700 : 400}>
              {label}
            </Text>
          </UnstyledButton>
        ))}
      </Group>
    </Group>
  );
}

function ExamplePicker({
  variant,
  cardId,
  emptyLabel,
}: {
  variant: DefinitionVariant;
  cardId: string;
  emptyLabel: string;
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
              {chosen?.name ?? emptyLabel}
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
          {emptyLabel}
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
