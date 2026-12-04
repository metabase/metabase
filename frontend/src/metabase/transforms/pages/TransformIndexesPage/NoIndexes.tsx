import { t } from "ttag";

import { Flex, Text } from "metabase/ui";

import TransformIndexesEmpty from "./assets/transform-indexes-empty.svg?component";

export function NoIndexes({ indexesSupported }: { indexesSupported: boolean }) {
  return (
    <Flex gap="lg" direction="column" justify="center" align="center" mih={360}>
      <TransformIndexesEmpty aria-hidden />
      <Text c="text-secondary" maw={360} ta="center">
        {indexesSupported
          ? t`Index the key columns of your transforms to make them faster and more efficient.`
          : t`This database doesn't support indexes on transform tables.`}
      </Text>
    </Flex>
  );
}
