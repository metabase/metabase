import { Fragment, type ReactNode } from "react";

import { PillTabNavigation } from "metabase/common/components/PillTabNavigation";
import {
  Box,
  Button,
  Center,
  Divider,
  Group,
  type GroupProps,
  Icon,
  Paper,
  Repeat,
  SegmentedControl,
  Skeleton,
  Stack,
  Text,
  Title,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";

import { V5SideBySide } from "../dimension_side_by_side/V5SideBySide";
import type { NewMetricMapping } from "../dimension_side_by_side/data";

import S from "./NewMetricSteps.module.css";

/**
 * Where a new metric's dimensions are mapped: in a second step, with a stepper
 * or only a title to tell it apart, under the chart, in a tab, or behind a
 * `switch` above the card (V9). `bottom-bar` is `titled-step` with the buttons
 * in a bar at the bottom, as in the embed wizard.
 */
export type DimensionsLayout = SteppedLayout | "below" | "tabs" | "switch";

/** The layouts where Next opens the mapping. */
type SteppedLayout = "step" | "titled-step" | "bottom-bar";

export const isTitledLayout = (layout: DimensionsLayout | undefined) =>
  layout === "titled-step" || layout === "bottom-bar";

export const isSteppedLayout = (
  layout: DimensionsLayout | undefined,
): layout is SteppedLayout => layout === "step" || isTitledLayout(layout);

/** The second step's title, and the button that opens it. */
const MAP_DIMENSIONS = "Map dimensions";

export const NEW_METRIC_STEPS = ["Definition", "Dimensions"] as const;

export type NewMetricStep = (typeof NEW_METRIC_STEPS)[number];

/** Where the author is in making a metric: its formula, then its dimensions. */
function NewMetricStepper({
  step,
  canOpenDimensions,
  onChange,
}: {
  step: NewMetricStep;
  canOpenDimensions: boolean;
  onChange: (step: NewMetricStep) => void;
}) {
  const activeIndex = NEW_METRIC_STEPS.indexOf(step);
  return (
    <Group gap="sm" wrap="nowrap">
      {NEW_METRIC_STEPS.map((label, index) => {
        const isActive = index === activeIndex;
        const isDone = index < activeIndex;
        const isReached = isActive || isDone;
        const isDisabled = label === "Dimensions" && !canOpenDimensions;
        return (
          <Fragment key={label}>
            {index > 0 && <Divider w="xl" />}
            <UnstyledButton
              aria-current={isActive ? "step" : undefined}
              disabled={isDisabled}
              style={{ cursor: isDisabled ? "default" : undefined }}
              onClick={() => onChange(label)}
            >
              <Group gap="sm" wrap="nowrap">
                <Center
                  w="1.5rem"
                  h="1.5rem"
                  bdrs="xl"
                  bg={isReached ? "core-brand" : "background_page-tertiary"}
                  c={isReached ? "text-primary-inverse" : "text-secondary"}
                >
                  {isDone ? (
                    <Icon name="check" size={12} />
                  ) : (
                    <Text size="sm" fw="bold" c="inherit">
                      {index + 1}
                    </Text>
                  )}
                </Center>
                <Text
                  fw={isActive ? "bold" : undefined}
                  c={isActive ? "text-primary" : "text-secondary"}
                >
                  {label}
                </Text>
              </Group>
            </UnstyledButton>
          </Fragment>
        );
      })}
    </Group>
  );
}

/** The steps as tabs, open in any order. */
export function NewMetricTabs({
  step,
  onChange,
}: {
  step: NewMetricStep;
  onChange: (step: NewMetricStep) => void;
}) {
  return (
    <PillTabNavigation
      tabs={NEW_METRIC_STEPS.map((label) => ({
        label,
        isSelected: label === step,
        onClick: () => onChange(label),
      }))}
    />
  );
}

/** V9: the steps as a switch above the card, as wide as it, open in any order. */
export function NewMetricSwitch({
  step,
  onChange,
}: {
  step: NewMetricStep;
  onChange: (step: NewMetricStep) => void;
}) {
  return (
    <SegmentedControl
      fullWidth
      flex="none"
      value={step}
      data={NEW_METRIC_STEPS.map((label) => ({ value: label, label }))}
      onChange={onChange}
    />
  );
}

/** The same on both steps, so the stepper next to the buttons stays put. */
const BUTTON_WIDTH = "4.5rem";

type StepActionsProps = {
  step: NewMetricStep;
  /** Why the author can't go on from this step. */
  problem: string | undefined;
  onCancel: () => void;
  onChangeStep: (step: NewMetricStep) => void;
  onSave: () => void;
};

/** Cancel and Next on the first step, Back and Save on the second. */
function NewMetricActions({
  step,
  isTitled,
  justify,
  problem,
  onCancel,
  onChangeStep,
  onSave,
}: StepActionsProps & {
  /** Next says what the second step is, in place of a stepper. */
  isTitled: boolean;
  justify?: GroupProps["justify"];
}) {
  const isDefinition = step === "Definition";
  const nextLabel = isTitled ? MAP_DIMENSIONS : "Next";
  return (
    <Group wrap="nowrap" justify={justify}>
      <Button
        miw={BUTTON_WIDTH}
        onClick={isDefinition ? onCancel : () => onChangeStep("Definition")}
      >
        {isDefinition ? "Cancel" : "Back"}
      </Button>
      <Tooltip label={problem} disabled={problem === undefined}>
        <Button
          variant="filled"
          miw={BUTTON_WIDTH}
          disabled={problem !== undefined}
          onClick={isDefinition ? () => onChangeStep("Dimensions") : onSave}
        >
          {isDefinition ? nextLabel : "Save"}
        </Button>
      </Tooltip>
    </Group>
  );
}

/** The step's buttons in the page's header, unless they're in the bottom bar. */
export function NewMetricHeaderActions({
  layout,
  canOpenDimensions,
  ...props
}: StepActionsProps & {
  layout: SteppedLayout;
  canOpenDimensions: boolean;
}) {
  if (layout === "bottom-bar") {
    return null;
  }
  return (
    <Group gap="xxl" wrap="nowrap" flex="none">
      {layout === "step" && (
        <NewMetricStepper
          step={props.step}
          canOpenDimensions={canOpenDimensions}
          onChange={props.onChangeStep}
        />
      )}
      <NewMetricActions {...props} isTitled={isTitledLayout(layout)} />
    </Group>
  );
}

/** The step's buttons in a bar that stays at the bottom while the page scrolls. */
export function NewMetricBottomBar(props: StepActionsProps) {
  return (
    <Box className={S.bottomBar}>
      <NewMetricActions {...props} isTitled justify="space-between" />
    </Box>
  );
}

/** In place of the mapping until the formula has a term. */
function NoDimensions({
  header,
  children,
}: {
  header?: ReactNode;
  children: string;
}) {
  return (
    <Stack gap="sm">
      {header}
      <Paper withBorder shadow="none" p="xl">
        <Text c="text-secondary">{children}</Text>
      </Paper>
    </Stack>
  );
}

const listOf = (names: string[]) =>
  names.length < 2
    ? names.join("")
    : `${names.slice(0, -1).join(", ")} and ${names.at(-1)}`;

/** Whether the columns of the formula's terms are here yet. */
type ColumnsState = {
  isLoading: boolean;
  /** The terms whose request failed. */
  failedNames: string[];
  onRetry: () => void;
};

/** The mapping's shape while its columns load: names on the left, a cell per term. */
function MappingSkeleton() {
  const cells = (height: string) => (
    <Repeat times={2}>
      <Skeleton h={height} flex={1} />
    </Repeat>
  );
  return (
    <Paper
      withBorder
      shadow="none"
      px="xl"
      py="lg"
      aria-busy
      aria-label="Loading dimensions"
    >
      <Stack gap="md">
        <Group wrap="nowrap" gap="md">
          <Box w="13rem" flex="none" />
          {cells("1.25rem")}
        </Group>
        <Skeleton h="0.875rem" w="10rem" />
        <Repeat times={5}>
          <Group wrap="nowrap" gap="md">
            <Skeleton h="2.5rem" w="13rem" flex="none" />
            {cells("2.5rem")}
          </Group>
        </Repeat>
      </Stack>
    </Paper>
  );
}

/** In place of the mapping when a term's columns couldn't be loaded. */
function ColumnsError({ failedNames, onRetry }: ColumnsState) {
  return (
    <Paper withBorder shadow="none" p="xl">
      <Stack gap="md" align="flex-start">
        <Text c="text-secondary">
          {`Something went wrong loading the columns for ${listOf(failedNames)}.`}
        </Text>
        <Button onClick={onRetry}>Try again</Button>
      </Stack>
    </Paper>
  );
}

/** Terms the API gave no columns for: nothing can map them. */
const termsWithoutColumns = ({ terms }: NewMetricMapping) =>
  terms.filter(({ dimensions }) => dimensions.length === 0);

/** In place of the mapping when no term has a column. */
const noColumnsMessage = (mapping: NewMetricMapping) =>
  `We couldn't find any columns for ${listOf(
    termsWithoutColumns(mapping).map(({ name }) => name),
  )}, so there's nothing to map yet.`;

const hasNoColumns = (mapping: NewMetricMapping) =>
  termsWithoutColumns(mapping).length === mapping.terms.length;

/** Why the mapping starts with no rows, or can't be complete, and what to do. */
function MappingNotice({ mapping }: { mapping: NewMetricMapping }) {
  const missing = termsWithoutColumns(mapping);
  const hasRows = mapping.dimensions.some(
    ({ members }) => Object.keys(members).length > 0,
  );
  const message =
    missing.length > 0
      ? `We couldn't find any columns for ${listOf(
          missing.map(({ name }) => name),
        )}, so no dimension can include ${missing.length > 1 ? "them" : "it"}.`
      : mapping.terms.length > 1 && !hasRows
        ? "None of these columns match by name. Click a column under Not in this metric, then its match in another column, or drag it into a row."
        : undefined;
  return message ? (
    <Text size="sm" c="text-secondary" px="xl" pt="md">
      {message}
    </Text>
  ) : null;
}

/** The Dimensions tab's mapping, for the terms of the new metric's formula. */
export function NewMetricDimensions({
  header,
  isTitled,
  columns,
  mapping,
  onChange,
}: {
  /** The Definition / Dimensions switch, above the card. */
  header?: ReactNode;
  isTitled: boolean;
  columns: ColumnsState;
  /** Missing until the formula has a term. */
  mapping: NewMetricMapping | undefined;
  onChange: (mapping: NewMetricMapping) => void;
}) {
  if (columns.isLoading || columns.failedNames.length > 0) {
    return (
      <Stack gap="sm">
        {header}
        {columns.isLoading ? (
          <MappingSkeleton />
        ) : (
          <ColumnsError {...columns} />
        )}
      </Stack>
    );
  }
  if (!mapping) {
    return (
      <NoDimensions header={header}>
        Add a measure or metric in Definition to choose the dimensions of your
        metric.
      </NoDimensions>
    );
  }
  if (hasNoColumns(mapping)) {
    return (
      <NoDimensions header={header}>{noColumnsMessage(mapping)}</NoDimensions>
    );
  }
  return (
    <Stack gap="sm" flex={1} mih={0}>
      {header}
      <Paper
        withBorder
        shadow="none"
        flex={1}
        mih={0}
        display="flex"
        style={{ flexDirection: "column", overflow: "hidden" }}
      >
        {isTitled && (
          <Title order={3} px="xxl" pt="xl">
            {MAP_DIMENSIONS}
          </Title>
        )}
        <MappingNotice mapping={mapping} />
        <V5SideBySide
          example={mapping}
          mapping={{
            dimensions: mapping.dimensions,
            onChange: (dimensions) => onChange({ ...mapping, dimensions }),
          }}
        />
      </Paper>
    </Stack>
  );
}

/** The mapping under the chart: the page scrolls, and it follows the formula. */
export function NewMetricDimensionsBelow({
  columns,
  mapping,
  onChange,
}: {
  columns: ColumnsState;
  /** Missing until the formula has a term. */
  mapping: NewMetricMapping | undefined;
  onChange: (mapping: NewMetricMapping) => void;
}) {
  return (
    <Stack gap="md" flex="none">
      <Title order={3}>Dimensions</Title>
      {columns.isLoading ? (
        <MappingSkeleton />
      ) : columns.failedNames.length > 0 ? (
        <ColumnsError {...columns} />
      ) : mapping && hasNoColumns(mapping) ? (
        <NoDimensions>{noColumnsMessage(mapping)}</NoDimensions>
      ) : mapping ? (
        <Paper withBorder shadow="none">
          <MappingNotice mapping={mapping} />
          <V5SideBySide
            key={mapping.terms.map(({ id }) => id).join()}
            example={mapping}
            mapping={{
              dimensions: mapping.dimensions,
              onChange: (dimensions) => onChange({ ...mapping, dimensions }),
            }}
            isFullHeight
          />
        </Paper>
      ) : (
        <NoDimensions>
          Add a measure or metric above to choose the dimensions of your metric.
        </NoDimensions>
      )}
    </Stack>
  );
}
