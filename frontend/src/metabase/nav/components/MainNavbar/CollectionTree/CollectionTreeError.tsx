import { getErrorMessage } from "metabase/api/utils";
import { Box, Flex, Icon, Tooltip } from "metabase/ui";

type CollectionTreeErrorProps = {
  depth: number;
  error: unknown;
};

export function CollectionTreeError({
  depth,
  error,
}: CollectionTreeErrorProps) {
  return (
    <Box component="ul">
      <Flex
        component="li"
        align="center"
        py="sm"
        pl={`${depth + 1}rem`}
        pr="sm"
      >
        <Tooltip label={getErrorMessage(error)}>
          <Icon name="warning" c="text-secondary" />
        </Tooltip>
      </Flex>
    </Box>
  );
}
