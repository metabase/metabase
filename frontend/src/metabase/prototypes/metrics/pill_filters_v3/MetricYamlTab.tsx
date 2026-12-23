import { CopyButton } from "metabase/common/components/CopyButton";
import {
  Box,
  Button,
  Group,
  Icon,
  Paper,
  Stack,
  Text,
  Textarea,
  Title,
} from "metabase/ui";

import type { MetricDimensions } from "../explorer_v3/dimensions";
import type { FormulaToken, MetricDraft } from "../explorer_v3/formula";
import type { Segment } from "../explorer_v3/segments";

import type { MatchState } from "./ComponentDimensionsTab";

const quote = (value: string) => JSON.stringify(value);

function formulaOf(tokens: FormulaToken[], nameOf: (id: string) => string) {
  return tokens
    .map((token) => {
      if (token.kind === "op") {
        return token.op;
      }
      if (token.kind === "paren") {
        return token.side;
      }
      return `[${nameOf(token.measureId)}]`;
    })
    .join(" ");
}

function toYaml({
  draft,
  nameOf,
  segments,
  dimensions,
  state,
}: {
  draft: MetricDraft;
  nameOf: (id: string) => string;
  segments: Segment[];
  dimensions: MetricDimensions;
  state: MatchState;
}) {
  const filterName = (filter: string) =>
    segments.find((segment) => segment.id === filter)?.name ?? filter;
  const terms = draft.formula.flatMap((token) =>
    token.kind === "term" ? [token] : [],
  );
  const addedIds =
    state.added ?? dimensions.mapped.map((dimension) => dimension.id);
  const allDimensions = [
    ...dimensions.mapped,
    ...dimensions.suggested,
    ...dimensions.unshared.map(({ dimension }) => dimension),
  ];
  const included = addedIds.flatMap(
    (id) => allDimensions.find((dimension) => dimension.id === id) ?? [],
  );

  const lines = [
    `name: ${quote(draft.name || "New metric")}`,
    "type: metric",
    `formula: ${quote(formulaOf(draft.formula, nameOf))}`,
    "measures:",
    ...terms.flatMap((term) => [
      `  - measure: ${quote(nameOf(term.measureId))}`,
      ...(term.filters.length > 0
        ? [
            "    filters:",
            ...term.filters.map(
              (filter) => `      - ${quote(filterName(filter))}`,
            ),
          ]
        : []),
    ]),
    ...(draft.where.length > 0
      ? [
          "filters:",
          ...draft.where.map(
            ({ filter }) => `  - ${quote(filterName(filter))}`,
          ),
        ]
      : []),
    "dimensions:",
    ...included.flatMap((dimension) => [
      `  - name: ${quote(state.names[dimension.id] ?? dimension.label)}`,
      `    type: ${state.kinds[dimension.id] ?? dimension.kind}`,
      ...(dimension.id === (state.defaultId ?? addedIds[0])
        ? ["    default: true"]
        : []),
    ]),
  ];
  return lines.join("\n");
}

export function MetricYamlTab(props: Parameters<typeof toYaml>[0]) {
  const yaml = toYaml(props);
  return (
    <Paper withBorder shadow="none" mt="md" p="xl">
      <Stack gap="lg">
        <Group justify="space-between" align="flex-start" wrap="nowrap">
          <Stack gap={4}>
            <Title order={4}>YAML definition</Title>
            <Text c="text-secondary">
              How this metric is stored as code, with its measures, filters and
              dimensions.
            </Text>
          </Stack>
          <Button leftSection={<Icon name="external" />}>
            {/* eslint-disable-next-line metabase/no-literal-metabase-strings -- prototype */}
            Open in Metabase Code
          </Button>
        </Group>
        <Box pos="relative">
          <Textarea
            value={yaml}
            readOnly
            autosize
            minRows={12}
            maxRows={28}
            styles={{
              input: {
                fontFamily: "var(--mb-default-monospace-font-family)",
                fontSize: "var(--mantine-font-size-sm)",
                lineHeight: 1.6,
                paddingRight: 48,
              },
            }}
          />
          <Box pos="absolute" top={10} right={12}>
            <CopyButton value={yaml} />
          </Box>
        </Box>
      </Stack>
    </Paper>
  );
}
