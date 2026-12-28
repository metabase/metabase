import { c } from "ttag";

import { RequiredFilterPrompt } from "metabase/querying/required-filter";
import { Box, Icon, Stack } from "metabase/ui";

import { useMetricsViewerContext } from "../../context";
import {
  getDefinitionSourceName,
  getDefinitionSources,
} from "../../utils/definition-sources";
import { getMissingRequiredFilters } from "../../utils/required-filter";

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
    setOpenRequiredFilterSourceIndex,
  } = useMetricsViewerContext();

  const prompts = getMissingRequiredFilters(
    getDefinitionSources(formulaEntities, definitions),
    metricSlots,
    modifiedDefinitionsBySlotIndex,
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
      {prompts.map(({ source, query, violation, dimension }) => {
        const name = getDefinitionSourceName(source);

        return (
          <Box
            key={source.index}
            data-testid="metrics-viewer-required-filter-prompt"
          >
            <RequiredFilterPrompt
              query={query}
              violation={violation}
              onTriggerClick={
                dimension
                  ? () => setOpenRequiredFilterSourceIndex(source.index)
                  : undefined
              }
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
