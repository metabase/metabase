import { c } from "ttag";

import { RequiredFilterPrompt } from "metabase/querying/required-filter";
import { Box, Icon, Stack } from "metabase/ui";
import type * as Lib from "metabase-lib";
import * as LibMetric from "metabase-lib/metric";

import { trackMetricsViewerFilterAdded } from "../../analytics";
import { useMetricsViewerContext } from "../../context";
import { isExpressionEntry } from "../../types/viewer-state";
import {
  applyDefinitionToFormulaEntities,
  getDefinitionSourceName,
  getDefinitionSources,
} from "../../utils/definition-sources";
import {
  findExpressionTokenSlot,
  findStandaloneSlot,
} from "../../utils/metric-slots";
import {
  addRequiredFilter,
  getRequiredFilterViolation,
} from "../../utils/required-filter";

type RequiredFilterPromptsProps = {
  /** Shows the prompts centred, with a filter icon, when there is no chart. */
  isInPlaceOfChart?: boolean;
};

/** Asks for a filter for each source that is not queried without one. */
export function RequiredFilterPrompts({
  isInPlaceOfChart = false,
}: RequiredFilterPromptsProps) {
  const {
    definitions,
    formulaEntities,
    metricSlots,
    modifiedDefinitionsBySlotIndex,
    setFormulaEntities,
  } = useMetricsViewerContext();

  const prompts = getDefinitionSources(formulaEntities, definitions).flatMap(
    (source) => {
      const { entity, entityIndex, token } = source;
      const slot =
        token && isExpressionEntry(entity)
          ? findExpressionTokenSlot(
              metricSlots,
              entityIndex,
              entity.tokens.indexOf(token),
            )
          : findStandaloneSlot(metricSlots, entityIndex);
      const definition =
        slot && modifiedDefinitionsBySlotIndex.get(slot.slotIndex);
      const found = definition && getRequiredFilterViolation(definition);
      return found ? [{ source, ...found }] : [];
    },
  );

  if (prompts.length === 0) {
    return null;
  }

  return (
    <Stack
      align="center"
      justify="center"
      gap="sm"
      h={isInPlaceOfChart ? "100%" : undefined}
    >
      {isInPlaceOfChart && <Icon name="filter" size={32} c="text-secondary" />}
      {prompts.map(({ source, query, violation }) => {
        const name = getDefinitionSourceName(source);
        const canAddFilter =
          LibMetric.dimensionForColumn(source.definition, violation.column) !=
          null;
        const handleAddFilter = (filter: Lib.Filterable) => {
          const definition = addRequiredFilter(
            source.definition,
            query,
            violation.column,
            filter,
          );
          if (definition) {
            trackMetricsViewerFilterAdded("metric_filter");
            setFormulaEntities(
              applyDefinitionToFormulaEntities(
                formulaEntities,
                source,
                definition,
              ),
            );
          }
        };

        return (
          <Box
            key={source.index}
            data-testid="metrics-viewer-required-filter-prompt"
          >
            <RequiredFilterPrompt
              query={query}
              violation={violation}
              onAddFilter={canAddFilter ? handleAddFilter : undefined}
              message={(trigger) =>
                c("{0} is a column name, {1} is the name of a measure")
                  .jt`Add a filter on ${trigger} to show ${name}`
              }
            />
          </Box>
        );
      })}
    </Stack>
  );
}
