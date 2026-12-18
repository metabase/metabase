import cx from "classnames";

import {
  DEFINITION_VARIANTS,
  DIMENSION_VARIANTS,
  type DefinitionVariant,
  ITERATIONS,
  type NewMetricVariant,
  isV5OrLater,
  setDefinitionVariant,
  setDimensionVariant,
  useDefinitionVariant,
  useDimensionVariant,
} from "metabase/common/metrics/definition-prototype";
import type { MetricPageParams } from "metabase/common/metrics/types";
import { useParams } from "metabase/router";
import {
  Badge,
  FixedSizeIcon,
  Group,
  Menu,
  Text,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";

import S from "./DefinitionVariantBar.module.css";
import { FloatingBar } from "./FloatingBar";
import {
  type PrototypeVariant,
  pickerExamples,
  useChosenExample,
} from "./exampleChoice";

/** Variants listed under Others, right of the variant buttons. */
const OTHER_VARIANTS: ReadonlySet<string> = new Set([
  "v7-tab-rework",
  "v7-custom-expression",
]);

type BarVariant = DefinitionVariant | NewMetricVariant;

/** The metric tabs' shared choice, which has no New-metric-only variants. */
const chooseDefinitionVariant = (variant: BarVariant) => {
  const option = DEFINITION_VARIANTS.find(({ value }) => value === variant);
  if (option) {
    setDefinitionVariant(option.value);
  }
};

/**
 * Floating controls at the bottom: which example a prototype starts the
 * metric from, and which metric definition prototype the tabs show.
 */
export function DefinitionVariantBar({
  options = DEFINITION_VARIANTS,
  value,
  onChange = chooseDefinitionVariant,
  exampleScope,
  emptyLabel = "This metric",
  withDimensionVariants = false,
  isRaised = false,
}: {
  /** Above the page's own bottom bar. */
  isRaised?: boolean;
  /** Also offer the Dimensions-tab-only prototypes. */
  withDimensionVariants?: boolean;
  options?: ReadonlyArray<{
    value: BarVariant;
    label: string;
    iteration: number;
  }>;
  /** Defaults to the metric tabs' shared choice. */
  value?: BarVariant;
  onChange?: (variant: BarVariant) => void;
  /** Whose examples the picker sets; defaults to the metric in the URL. */
  exampleScope?: string;
  /** What starting from no example is called. */
  emptyLabel?: string;
}) {
  const sharedVariant = useDefinitionVariant();
  const dimensionVariant = useDimensionVariant();
  const isDimensionVariant =
    withDimensionVariants && dimensionVariant !== "none";
  const definitionVariant = value ?? sharedVariant;
  const variant: PrototypeVariant = isDimensionVariant
    ? dimensionVariant
    : definitionVariant;
  const allOptions: ReadonlyArray<{
    value: PrototypeVariant;
    label: string;
    iteration: number;
    onSelect: () => void;
  }> = [
    ...options.map((option) => ({
      ...option,
      onSelect: () => {
        setDimensionVariant("none");
        onChange(option.value);
      },
    })),
    ...(withDimensionVariants ? DIMENSION_VARIANTS : []).map((option) => ({
      ...option,
      onSelect: () => setDimensionVariant(option.value),
    })),
  ];
  const { cardId } = useParams<MetricPageParams>();
  const scope = exampleScope ?? cardId;
  const iteration =
    allOptions.find((option) => option.value === variant)?.iteration ?? 4;
  const shownOptions = allOptions.filter(
    (option) => option.iteration === iteration && option.value !== "current",
  );
  const mainOptions = shownOptions.filter(
    (option) => !OTHER_VARIANTS.has(option.value),
  );
  const otherOptions = shownOptions.filter((option) =>
    OTHER_VARIANTS.has(option.value),
  );
  const selectedOther = otherOptions.find((option) => option.value === variant);
  const currentOption = allOptions.find((option) => option.value === "current");
  // The New metric page has no Iteration 8 yet.
  const shownIterations = ITERATIONS.filter((value) =>
    allOptions.some((option) => option.iteration === value),
  );

  return (
    <FloatingBar isRaised={isRaised}>
      <Menu position="top" shadow="md">
        <Menu.Target>
          <UnstyledButton className={S.bar} px="md" py={9}>
            <Group gap="xs" wrap="nowrap">
              <Text size="sm" fw={700}>
                {variant === "current" ? "Current" : `Iteration ${iteration}`}
              </Text>
              <FixedSizeIcon name="chevronup" c="text-secondary" />
            </Group>
          </UnstyledButton>
        </Menu.Target>
        <Menu.Dropdown>
          {currentOption && (
            <Menu.Item
              rightSection={
                variant === "current" && <FixedSizeIcon name="check" />
              }
              onClick={currentOption.onSelect}
            >
              Current
            </Menu.Item>
          )}
          {shownIterations.map((value) => (
            <Menu.Item
              key={value}
              rightSection={
                value === iteration &&
                variant !== "current" && <FixedSizeIcon name="check" />
              }
              onClick={() =>
                (value !== iteration || variant === "current") &&
                allOptions
                  .find((option) => option.iteration === value)
                  ?.onSelect()
              }
            >
              Iteration {value}
            </Menu.Item>
          ))}
        </Menu.Dropdown>
      </Menu>
      {variant !== "current" && (
        <Group className={S.bar} gap={2} p={3} wrap="nowrap">
          <Text size="sm" pl="md">
            Variant:
          </Text>
          {mainOptions.map(({ value, label, onSelect }) => (
            <UnstyledButton
              key={value}
              className={cx(S.option, { [S.selected]: value === variant })}
              px="md"
              py={6}
              aria-pressed={value === variant}
              onClick={onSelect}
            >
              <Text size="sm" c="inherit" fw={value === variant ? 700 : 400}>
                {label}
              </Text>
            </UnstyledButton>
          ))}
        </Group>
      )}
      {variant !== "current" && otherOptions.length > 0 && (
        <Menu position="top" shadow="md">
          <Menu.Target>
            <UnstyledButton className={S.bar} px="md" py={9}>
              <Group gap="xs" wrap="nowrap">
                <Text size="sm" fw={selectedOther ? 700 : 400}>
                  {selectedOther ? `Others: ${selectedOther.label}` : "Others"}
                </Text>
                <FixedSizeIcon name="chevronup" c="text-secondary" />
              </Group>
            </UnstyledButton>
          </Menu.Target>
          <Menu.Dropdown>
            {otherOptions.map(({ value, label, onSelect }) => (
              <Menu.Item
                key={value}
                rightSection={
                  value === variant && <FixedSizeIcon name="check" />
                }
                onClick={onSelect}
              >
                {label}
              </Menu.Item>
            ))}
          </Menu.Dropdown>
        </Menu>
      )}
      {variant !== "current" && scope != null && (
        <ExamplePicker
          key={variant}
          variant={
            withDimensionVariants && isV5OrLater(variant)
              ? "v5-dimensions"
              : variant
          }
          cardId={scope}
          emptyLabel={emptyLabel}
        />
      )}
    </FloatingBar>
  );
}

function ExamplePicker({
  variant,
  cardId,
  emptyLabel,
}: {
  variant: PrototypeVariant;
  cardId: string;
  emptyLabel: string;
}) {
  const [exampleId, setExampleId] = useChosenExample(variant, cardId);
  const { newExamples, otherExamples } = pickerExamples(variant);
  const examples = [...newExamples, ...otherExamples];
  const chosen = examples.find(({ id }) => id === exampleId);

  return (
    <Menu position="top" shadow="md" width={320}>
      <Menu.Target>
        <UnstyledButton className={S.bar} px="md" py={9}>
          <Group gap="xs" wrap="nowrap">
            <FixedSizeIcon name="metric" c="text-secondary" />
            <Text size="sm" fw={700} truncate maw="14rem">
              Examples: {chosen?.name ?? emptyLabel}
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
              <Group gap="sm" wrap="nowrap">
                {example.name}
                {newExamples.includes(example) && (
                  <Badge size="sm" flex="none">
                    New
                  </Badge>
                )}
              </Group>
            </Menu.Item>
          </Tooltip>
        ))}
      </Menu.Dropdown>
    </Menu>
  );
}
