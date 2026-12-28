import { c } from "ttag";

import { RequiredFilterPrompt } from "metabase/querying/required-filter";
import { Box, Stack } from "metabase/ui";

import { useMetricsViewerContext } from "../../context";
import { getDefinitionSourceName } from "../../utils/definition-sources";
import type { MissingRequiredFilter } from "../../utils/required-filter";

type RequiredFilterPromptsProps = {
  prompts: MissingRequiredFilter[];
};

/** Asks for a filter for each source that is not queried without one. */
export function RequiredFilterPrompts({ prompts }: RequiredFilterPromptsProps) {
  const { setOpenRequiredFilterSourceIndex } = useMetricsViewerContext();

  if (prompts.length === 0) {
    return null;
  }

  return (
    <Stack align="center" justify="center" gap="sm">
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
